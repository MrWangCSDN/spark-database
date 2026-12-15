package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.ReadOnlySql;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

/** Parse Spark's dbtable form, retaining the user's SQL (including the date placeholder) for export. */
record ConfigurationQuery(String side, String stored, String statement, PlainSelect select, Table table) {
    private static final Pattern SELECT = Pattern.compile("(?is)^select\\b.*");
    private static final String IDENTIFIER = "(?:[\\p{L}_][\\p{L}\\p{N}_$]*|\"[^\"]+\"|`[^`]+`)";
    private static final Pattern TABLE = Pattern.compile(IDENTIFIER + "(?:\\." + IDENTIFIER + ")?");

    static ConfigurationQuery parse(String sql, boolean origin) {
        String side = origin ? "源" : "目标";
        String alias = origin ? " orig" : " dest";
        String input = sql.strip();
        if (input.endsWith(";")) input = input.substring(0,input.length()-1).stripTrailing();
        if (SELECT.matcher(input).matches()) input = "(" + input + ")" + alias;
        else if (input.startsWith("(")) {
            if (input.endsWith(")")) input += alias;
        } else if (!TABLE.matcher(input).matches()) throw invalid(side);

        String statement = "SELECT * FROM " + input.replace("${HDRQ}", LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE));
        try {
            var root = ReadOnlySql.parse(statement);
            // The stored value must be one FROM item. In particular a trailing WHERE breaks Spark predicates.
            if (root.getJoins()!=null || root.getWhere()!=null || root.getOrderByElements()!=null
                    || root.getLimit()!=null || root.getOffset()!=null || root.getFetch()!=null
                    || root.getGroupBy()!=null || root.getHaving()!=null) throw invalid(side);
            var current = root;
            while (current.getFromItem() instanceof ParenthesedSelect nested) {
                if (nested.getAlias()==null || nested.getAlias().getAliasColumns()!=null
                        || nested.getWithItemsList()!=null || !(nested.getSelect() instanceof PlainSelect next)
                        || next.getWithItemsList()!=null) throw invalid(side);
                current = next;
            }
            if (!(current.getFromItem() instanceof Table table) || table.getNameParts().size()>2
                    || table.getAlias()!=null && table.getAlias().getAliasColumns()!=null) throw invalid(side);
            return new ConfigurationQuery(side, input, statement, root, table);
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            throw invalid(side);
        }
    }

    private static ApiException invalid(String side) {
        return ApiException.badRequest("INVALID_CONFIGURATION_SQL",side+" SQL 仅支持表名或单条只读 SELECT 查询，请检查语法、函数及主表");
    }

    // A schema selects the database-local namespace. The first physical table identifies the configuration.
    String mainTableName() {
        return unquote(table.getName());
    }

    static String unquote(String text) {
        if (text.length()>1 && (text.startsWith("\"") || text.startsWith("`"))) {
            String quote = text.substring(0,1);
            return text.substring(1,text.length()-1).replace(quote+quote,quote);
        }
        return text;
    }

    static UnaryOperator<String> identifiers(DatabaseMetaData metadata) throws SQLException {
        boolean upper=metadata.storesUpperCaseIdentifiers();
        boolean lower=metadata.storesLowerCaseIdentifiers();
        return name -> {
            if (name.startsWith("\"") || name.startsWith("`")) return unquote(name);
            if (upper) return name.toUpperCase(Locale.ROOT);
            if (lower) return name.toLowerCase(Locale.ROOT);
            return name;
        };
    }

    /** Only a direct, unrenamed column can still represent an indexed main-table column. */
    enum Projection { ORIGINAL, RENAMED, COMPUTED }

    Map<String,Projection> projections(List<String> physical, UnaryOperator<String> identifier) {
        var columns = new LinkedHashMap<String,Projection>();
        for (String name : physical) add(columns, name, Projection.ORIGINAL);
        return project(select, columns, identifier);
    }

    private Map<String,Projection> project(PlainSelect layer, Map<String,Projection> physical,
                                           UnaryOperator<String> identifier) {
        FromItem main = layer.getFromItem();
        var input = main instanceof ParenthesedSelect nested
            ? project((PlainSelect)nested.getSelect(), physical, identifier) : physical;
        var result = new LinkedHashMap<String,Projection>();
        var resolver = new ProjectionResolver(layer,input,identifier);
        for (var item : layer.getSelectItems()) {
            var expression = item.getExpression();
            if (expression instanceof AllColumns) {
                if (expression instanceof AllTableColumns star) {
                    if (!resolver.belongs(star.getTable())) throw unknown(star.toString());
                } else if (layer.getJoins()!=null && !layer.getJoins().isEmpty()) {
                    throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",side+" SQL 多表查询请使用主表别名.* 或逐列指定主表字段");
                }
                input.forEach((name,column) -> add(result,name,column));
                continue;
            }
            String label = item.getAlias()==null ? null : unquote(item.getAlias().getName());
            if (expression instanceof Column column) {
                String name = unquote(column.getColumnName());
                var projection = resolver.resolve(column);
                // A later wrapper cannot turn a renamed or computed result back into a key.
                if (label!=null && !canonical(label).equals(canonical(name))) projection = Projection.RENAMED;
                add(result,label==null ? name : label,projection);
            } else {
                if (label==null) throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",
                    side+" SQL 计算列请使用 AS 指定结果别名");
                add(result,label,resolver.expression(expression));
            }
        }
        return result;
    }

    private final class ProjectionResolver {
        private final PlainSelect layer;
        private final Map<String,Projection> input;
        private final UnaryOperator<String> identifier;
        private final Map<String,Set<String>> groupedTotals;

        ProjectionResolver(PlainSelect layer, Map<String,Projection> input, UnaryOperator<String> identifier) {
            this.layer=layer;
            this.input=input;
            this.identifier=identifier;
            this.groupedTotals=GroupedJoin.totals(layer,identifier);
        }

        private boolean belongs(Table qualifier) {
            FromItem main=layer.getFromItem();
            if (qualifier.getSchemaName()!=null) {
                if (main.getAlias()!=null || !(main instanceof Table table) || table.getSchemaName()==null
                        || !identifier.apply(table.getSchemaName()).equals(identifier.apply(qualifier.getSchemaName()))) {
                    return false;
                }
            }
            String name = main.getAlias()!=null ? main.getAlias().getName() : ((Table)main).getName();
            return identifier.apply(name).equals(identifier.apply(qualifier.getName()));
        }

        private boolean isGroupedTotal(Column column) {
            Table owner=column.getTable();
            return owner!=null && owner.getSchemaName()==null && owner.getName()!=null
                    && groupedTotals.getOrDefault(identifier.apply(owner.getName()),Set.of())
                            .contains(identifier.apply(column.getColumnName()));
        }

        private ApiException standaloneTotal() {
            return ApiException.badRequest("SQL_FIELD_NOT_FOUND",
                side+" SQL 分组汇总列须与主表字段在同一结果表达式中计算，不能单独输出");
        }

        private Projection resolve(Column column) {
            String name = canonical(unquote(column.getColumnName()));
            if (column.getTable()!=null && column.getTable().getName()!=null) {
                if (!belongs(column.getTable())) {
                    if (isGroupedTotal(column)) throw standaloneTotal();
                    throw unknown(column.toString());
                }
            } else if (layer.getJoins()!=null) {
                // RIGHT/FULL joins with merged columns can return the other table's value.
                for (var join : layer.getJoins()) {
                    if (!(join.isRight() || join.isFull())) continue;
                    if (join.isNatural() || join.getUsingColumns()!=null && join.getUsingColumns().stream()
                            .anyMatch(c -> canonical(unquote(c.getColumnName())).equals(name))) {
                        throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",
                            side+" SQL 请用主表别名明确指定关联查询中的字段 "+column);
                    }
                }
            }
            var projection=input.get(name);
            if (projection==null) throw unknown(column.toString());
            return projection;
        }

        private Projection expression(Expression expression) {
            var visitor = new ExpressionVisitorAdapter() {
                boolean mainColumn;
                boolean groupedTotal;

                @Override public void visit(Column column) {
                    if (isGroupedTotal(column)) {
                        groupedTotal=true;
                    } else {
                        resolve(column);
                        mainColumn=true;
                    }
                }

                @Override public void visit(AllTableColumns all) {
                    if (!belongs(all.getTable())) throw unknown(all.toString());
                }

                @Override public void visit(AnalyticExpression window) {
                    super.visit(window);
                    if (window.getPartitionExpressionList()!=null) window.getPartitionExpressionList().accept(this);
                    if (window.getOrderByElements()!=null)
                        window.getOrderByElements().forEach(order -> order.getExpression().accept(this));
                    if (window.getFilterExpression()!=null) window.getFilterExpression().accept(this);
                }

                @Override public void visit(ParenthesedSelect select) { throw unknown("（标量子查询）"); }
                @Override public void visit(Select select) { throw unknown("（子查询）"); }
            };
            expression.accept(visitor);
            if (visitor.groupedTotal && !visitor.mainColumn) throw standaloneTotal();
            return Projection.COMPUTED;
        }
    }

    private void add(Map<String,Projection> result, String label, Projection projection) {
        if (result.putIfAbsent(canonical(label),projection)!=null) {
            throw ApiException.badRequest("DUPLICATE_FIELD_NAME",side+" SQL 查询字段重复，请检查字段名或别名 "+label);
        }
    }

    ApiException unknown(String name) {
        return ApiException.badRequest("SQL_FIELD_NOT_FOUND",side+" SQL 查询字段 "+name+" 在表中不存在，请检查主表 "+table.getName());
    }
}
