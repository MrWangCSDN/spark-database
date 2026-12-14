package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.ReadOnlySql;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    static String unquote(String text) {
        if (text.length()>1 && (text.startsWith("\"") || text.startsWith("`"))) {
            String quote = text.substring(0,1);
            return text.substring(1,text.length()-1).replace(quote+quote,quote);
        }
        return text;
    }

    /** Trace result_q and other projection layers so an expression or a joined column cannot impersonate a key. */
    Map<String,String> projections(List<String> physical) {
        var columns = new LinkedHashMap<String,String>();
        for (String name : physical) add(columns, name, canonical(name));
        var result = project(select, columns);
        for (String label : result.keySet()) {
            if (!columns.containsKey(label)) throw unknown(label);
        }
        return result;
    }

    // A blank value means the result is a computed value with no direct physical column.
    private Map<String,String> project(PlainSelect layer, Map<String,String> physical) {
        FromItem main = layer.getFromItem();
        var input = main instanceof ParenthesedSelect nested
            ? project((PlainSelect)nested.getSelect(), physical) : physical;
        var result = new LinkedHashMap<String,String>();
        for (var item : layer.getSelectItems()) {
            var expression = item.getExpression();
            if (expression instanceof AllColumns) {
                if (expression instanceof AllTableColumns star) {
                    if (!belongs(star.getTable(),main)) throw unknown(star.toString());
                } else if (layer.getJoins()!=null && !layer.getJoins().isEmpty()) {
                    throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",side+" SQL 多表查询请使用主表别名.* 或逐列指定主表字段");
                }
                input.forEach((name,column) -> add(result,name,column));
                continue;
            }
            String label = item.getAlias()==null ? null : unquote(item.getAlias().getName());
            String direct = "";
            if (expression instanceof Column column) {
                String name = unquote(column.getColumnName());
                if (!belongs(column.getTable(),main) || !input.containsKey(canonical(name))) throw unknown(column.toString());
                direct = input.get(canonical(name));
                if (label==null) label = name;
            }
            if (label==null) throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",
                side+" SQL 查询字段在表中不存在，计算列请使用主表字段名作为别名");
            add(result,label,direct);
        }
        return result;
    }

    private boolean belongs(Table qualifier, FromItem main) {
        if (qualifier==null || qualifier.getName()==null) return true;
        String name = main.getAlias()!=null ? main.getAlias().getName() : ((Table)main).getName();
        return unquote(name).equalsIgnoreCase(unquote(qualifier.getName()));
    }

    private void add(Map<String,String> result, String label, String direct) {
        if (result.putIfAbsent(canonical(label),direct)!=null) {
            throw ApiException.badRequest("DUPLICATE_FIELD_NAME",side+" SQL 查询字段重复，请检查字段名或别名 "+label);
        }
    }

    ApiException unknown(String name) {
        return ApiException.badRequest("SQL_FIELD_NOT_FOUND",side+" SQL 查询字段 "+name+" 在表中不存在，请检查主表 "+table.getName());
    }
}
