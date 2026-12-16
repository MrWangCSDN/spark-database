package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.ReadOnlySql;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** An IN subquery is a filter on a single grouped column, never a source of output fields. */
final class GroupedIn extends TablesNamesFinder {
    private static final Set<String> COMPARISONS = Set.of("=","<>","!=","<",">","<=",">=");
    // Intersection of the existing BD and Axon function lists for this new filter grammar.
    private static final Set<String> FUNCTIONS = Set.of("COALESCE","NULLIF","NVL","CAST","ROUND","ABS",
        "TRUNC","CEIL","CEILING","FLOOR","CONCAT","SUBSTR","SUBSTRING","TRIM","LTRIM","RTRIM",
        "UPPER","LOWER","LENGTH","CHAR_LENGTH","TO_CHAR","TO_DATE","DATE_TRUNC","EXTRACT");
    private static final Set<String> SESSION_KEYWORDS = Set.of("CURRENT_DATE","CURRENT_TIME","CURRENT_TIMESTAMP",
        "LOCALTIME","LOCALTIMESTAMP","CURRENT_USER","SESSION_USER","SYSTEM_USER","USER","CURRENT_ROLE",
        "CURRENT_SCHEMA","CURRENT_CATALOG");
    private static final Set<String> CAST_TYPES = Set.of("smallint","int2","integer","int","int4","bigint","int8",
        "decimal","numeric","real","float","float4","float8","double precision","char","character","varchar",
        "character varying","text","boolean","bool","date","time","timestamp","timestamptz","timetz","interval");

    record LocalColumn(List<String> tables, String column, String description) {}

    private final Set<PlainSelect> filters = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Expression> allowed = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<LocalColumn> locals = new LinkedHashSet<>();
    private final String side;
    private boolean inFilter;
    private int selectCount;

    private GroupedIn(String side) { this.side=side; }

    static List<LocalColumn> validate(ReadOnlySql.ParsedSelect parsed, PlainSelect main, String side) {
        if (!parsed.inSubquery()) return List.of();
        var check=new GroupedIn(side);
        // Only the business SELECT can grant access, not its orig/dest and result_q wrappers.
        var layer=parsed.select();
        while (layer.getFromItem() instanceof ParenthesedSelect wrapper) {
            check.allowed.add(wrapper);
            layer=(PlainSelect)wrapper.getSelect();
        }
        if (main.getJoins()!=null) {
            for (var join : main.getJoins()) {
                if (join.getRightItem() instanceof ParenthesedSelect right) check.allowed.add(right);
            }
        }
        leaves(main.getWhere(), outer -> {
            if (outer instanceof ExistsExpression exists && exists.getRightExpression() instanceof ParenthesedSelect sub
                    && sub.getWithItemsList()==null && sub.getSelect() instanceof PlainSelect filter) {
                check.allowFilter(filter);
                check.allowed.add(sub);
            }
        });
        check.getTables((Statement)parsed.select());
        // TablesNamesFinder is not exhaustive. A SELECT missed by the AST walk must fail closed.
        if (check.selectCount!=parsed.selectCount()) throw check.invalid("存在无法核对的额外子查询");
        return List.copyOf(check.locals);
    }

    private void allowFilter(PlainSelect filter) {
        if (!simple(filter) || filter.getGroupBy()!=null || filter.getHaving()!=null || filter.getSelectItems().size()!=1)
            throw invalid("EXISTS 内层须使用 SELECT 1 或 SELECT * 关联基础表");
        var projection=filter.getSelectItems().get(0);
        if (projection.getAlias()!=null || !(star(projection.getExpression()) || one(projection.getExpression())))
            throw invalid("EXISTS 内层仅支持无别名的 SELECT 1 或 SELECT *");
        tables(filter);
        filters.add(filter);
        leaves(filter.getWhere(), leaf -> {
            if (leaf instanceof InExpression in && in.getRightExpression() instanceof Select) allowMembership(in);
            else if (leaf instanceof ComparisonOperator comparison && COMPARISONS.contains(comparison.getStringExpression()))
                allowLookup(comparison);
        });
    }

    private static void leaves(Expression expr, Consumer<Expression> consumer) {
        if (expr instanceof Parenthesis group) leaves(group.getExpression(),consumer);
        else if (expr instanceof NotExpression not) {
            if (!(unwrap(not.getExpression()) instanceof InExpression)) leaves(not.getExpression(),consumer);
        } else if (expr instanceof AndExpression || expr instanceof OrExpression) {
            var binary=(BinaryExpression)expr;
            leaves(binary.getLeftExpression(),consumer);
            leaves(binary.getRightExpression(),consumer);
        } else if (expr!=null) consumer.accept(expr);
    }

    @Override public void visit(PlainSelect select) {
        selectCount++;
        boolean previous=inFilter;
        inFilter=previous || filters.contains(select);
        super.visit(select);
        // TablesNamesFinder 4.9 omits these two clauses.
        if (select.getOrderByElements()!=null) select.getOrderByElements().forEach(o -> o.getExpression().accept(this));
        if (select.getGroupBy()!=null && select.getGroupBy().getGroupByExpressionList()!=null) {
            for (var column : select.getGroupBy().getGroupByExpressionList())
                if (column instanceof Expression expr) expr.accept(this);
        }
        inFilter=previous;
    }

    @Override public void visit(InExpression in) {
        if (in.getRightExpression() instanceof Select && !allowed.contains(in))
            throw invalid("仅支持 EXISTS / NOT EXISTS 的 WHERE 中使用单列分组 IN 子查询");
        super.visit(in);
    }

    @Override public void visit(ParenthesedSelect sub) {
        if (!allowed.contains(sub))
            throw invalid("分组 IN 和常量列表中不能再嵌套其他查询");
        super.visit(sub);
    }

    // These are no-ops in TablesNamesFinder 4.9, including for an operand containing a SELECT.
    @Override public void visit(IsNullExpression test) { test.getLeftExpression().accept(this); }
    @Override public void visit(IsBooleanExpression test) { test.getLeftExpression().accept(this); }

    @Override public void visit(Function function) {
        if (inFilter && !allowed.contains(function) && !FUNCTIONS.contains(function.getName().toUpperCase(Locale.ROOT)))
            throw invalid("EXISTS 内含未支持的函数，聚合只允许分组 IN 的 HAVING 使用 COUNT(*) 或 COUNT(1)");
        super.visit(function);
    }

    @Override public void visit(Column column) {
        if (owner(column)==null && SESSION_KEYWORDS.contains(column.getColumnName().toUpperCase(Locale.ROOT)))
            throw invalid("分组 IN 筛选不支持会话变量，请使用基础表字段");
        super.visit(column);
    }

    @Override public void visit(JdbcNamedParameter parameter) { throw invalid("不支持参数占位符"); }
    @Override public void visit(TimeKeyExpression time) {
        if (inFilter) throw invalid("分组 IN 筛选不支持会话时间，请使用业务日期字段");
    }

    @Override public void visit(CastExpression cast) {
        if (inFilter && !CAST_TYPES.contains(cast.getColDataType().getDataType().toLowerCase(Locale.ROOT)))
            throw invalid("CAST 仅支持内置基础类型");
        super.visit(cast);
    }

    @Override public void visit(AnalyticExpression window) {
        if (inFilter) throw invalid("分组 IN 所在的 EXISTS 中不支持窗口函数");
        super.visit(window);
    }

    // A separate scalar date comparison may share the same WHERE with a grouped membership.
    private void allowLookup(ComparisonOperator comparison) {
        var left=comparison.getLeftExpression();
        var right=comparison.getRightExpression();
        var value=left instanceof Column ? right : right instanceof Column ? left : null;
        if (value instanceof ParenthesedSelect sub && sub.getWithItemsList()==null
                && sub.getSelect() instanceof PlainSelect q && simple(q) && q.getFromItem() instanceof Table && q.getJoins()==null
                && q.getSelectItems().size()==1 && q.getGroupBy()==null && q.getHaving()==null) {
            var result=unwrap(q.getSelectItem(0).getExpression());
            if ((result instanceof Addition || result instanceof Subtraction) && result instanceof BinaryExpression date
                    && date.getRightExpression() instanceof IntervalExpression interval
                    && interval.getParameter()!=null && interval.getParameter().startsWith("'"))
                result=unwrap(date.getLeftExpression());
            var sources=tables(q);
            if (result instanceof Column column && belongs(column,sources.get(0))) {
                if (owner(column)==null) requireLocal(sources,column,"日期子查询");
                allowed.add(sub);
            }
        }
    }

    private void allowMembership(InExpression in) {
        Expression inner=in.getRightExpression();
        while (inner instanceof ParenthesedSelect sub && sub.getWithItemsList()==null
                && sub.getOrderByElements()==null && sub.getLimit()==null && sub.getOffset()==null && sub.getFetch()==null) {
            allowed.add(sub);
            inner=sub.getSelect();
        }
        if (in.isNot() || in.isGlobal() || !(unwrap(in.getLeftExpression()) instanceof Column)
                || !(inner instanceof PlainSelect query))
            throw invalid("仅支持 EXISTS / NOT EXISTS 的 WHERE 中使用单列分组 IN 子查询");
        checkGrouping(query);
        allowed.add(in);
    }

    private void checkGrouping(PlainSelect query) {
        var group=query.getGroupBy();
        if (!simple(query) || query.getSelectItems().size()!=1
                || !(unwrap(query.getSelectItem(0).getExpression()) instanceof Column selected)
                || group==null || group.isMysqlWithRollup() || group.getGroupingSets()!=null && !group.getGroupingSets().isEmpty()
                || group.getGroupByExpressionList()==null || group.getGroupByExpressionList().size()!=1
                || !(group.getGroupByExpressionList().get(0) instanceof Expression key)
                || !(unwrap(key) instanceof Column grouped)
                || !name(selected.getColumnName()).equals(name(grouped.getColumnName())))
            throw invalid("IN 子查询须从基础表选一列，并按该列 GROUP BY");
        var sources=tables(query);
        if (sources.stream().noneMatch(table -> belongs(selected,table) && belongs(grouped,table)))
            throw invalid("IN 子查询须选择并按同一张内层基础表的字段分组");
        if (owner(selected)==null && owner(grouped)==null) requireLocal(sources,selected,"IN 子查询");
        var having=unwrap(query.getHaving());
        if (having instanceof ComparisonOperator comparison && COMPARISONS.contains(comparison.getStringExpression())) {
            var left=unwrap(comparison.getLeftExpression());
            var right=unwrap(comparison.getRightExpression());
            if (count(left) && integer(right)) { allowed.add(left); return; }
            if (count(right) && integer(left)) { allowed.add(right); return; }
        }
        throw invalid("IN 子查询的 HAVING 只支持 COUNT(*) 或 COUNT(1) 与整数比较");
    }

    private static boolean simple(PlainSelect q) {
        return q.getWithItemsList()==null && q.getDistinct()==null && q.getOrderByElements()==null
            && q.getLimit()==null && q.getOffset()==null && q.getFetch()==null && q.getTop()==null
            && q.getQualify()==null && (q.getWindowDefinitions()==null || q.getWindowDefinitions().isEmpty());
    }

    private List<Table> tables(PlainSelect query) {
        var sources=new ArrayList<Table>();
        collectTables(query.getFromItem(),sources);
        if (query.getJoins()!=null) query.getJoins().forEach(join -> collectTables(join.getRightItem(),sources));
        return sources;
    }

    private void collectTables(FromItem item, List<Table> sources) {
        if (item instanceof ParenthesedFromItem group && group.getAlias()==null) {
            collectTables(group.getFromItem(),sources);
            if (group.getJoins()!=null) group.getJoins().forEach(join -> collectTables(join.getRightItem(),sources));
        } else if (item instanceof Table table && table.getNameParts().size()==1
                && (table.getAlias()==null || table.getAlias().getAliasColumns()==null)
                && name(table.getName()).matches("[a-z_][a-z0-9_$]{0,255}")) {
            sources.add(table);
        } else throw invalid("分组 IN 仅支持同一库下不带 schema 的普通基础表");
    }

    private void requireLocal(List<Table> sources, Column column, String description) {
        locals.add(new LocalColumn(sources.stream().map(Table::getFullyQualifiedName).distinct().toList(),
            column.getColumnName(),description));
    }

    private static boolean belongs(Column column, Table table) {
        String qualifier=table.getAlias()==null ? table.getName() : table.getAlias().getName();
        return owner(column)==null || owner(column).equals(name(qualifier));
    }

    private static String owner(Column c) {
        return c.getTable()==null ? null : name(c.getTable().getFullyQualifiedName());
    }

    private static String name(String value) {
        return value.startsWith("\"") || value.startsWith("`") ? ConfigurationQuery.unquote(value) : value.toLowerCase(Locale.ROOT);
    }

    private static Expression unwrap(Expression value) {
        while (value instanceof Parenthesis group) value=group.getExpression();
        return value;
    }

    private static boolean integer(Expression value) {
        var expr=unwrap(value);
        return expr instanceof LongValue || expr instanceof SignedExpression sign
            && (sign.getSign()=='-' || sign.getSign()=='+') && unwrap(sign.getExpression()) instanceof LongValue;
    }

    private static boolean count(Expression value) {
        if (!(unwrap(value) instanceof Function f) || !"COUNT".equalsIgnoreCase(f.getName()) || f.isDistinct()
                || f.isUnique() || f.isAllColumns() || f.getOrderByElements()!=null || f.getKeep()!=null
                || f.getParameters()==null || f.getParameters().size()!=1) return false;
        var parameter=f.getParameters().get(0);
        return star(parameter) || one(parameter);
    }

    private static boolean one(Expression value) {
        return unwrap(value) instanceof LongValue n && BigInteger.ONE.equals(n.getBigIntegerValue());
    }

    private static boolean star(Expression value) {
        return value.getClass()==AllColumns.class && value instanceof AllColumns star
            && star.getExceptColumns()==null && star.getReplaceExpressions()==null;
    }

    private ApiException invalid(String message) {
        return ApiException.badRequest("INVALID_CONFIGURATION_SQL",side+" SQL "+message);
    }
}
