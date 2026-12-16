package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** An IN subquery is a filter on a single grouped column, never a source of output fields. */
final class GroupedIn extends TablesNamesFinder {
    private static final Set<String> COMPARISONS = Set.of("=","<>","!=","<",">","<=",">=");
    private static final Set<String> AGGREGATES = Set.of("COUNT","SUM","AVG","MIN","MAX");
    private final Set<PlainSelect> filters = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Expression> allowed = Collections.newSetFromMap(new IdentityHashMap<>());
    private final String side;
    private boolean inFilter;
    private boolean inValues;

    private GroupedIn(String side) { this.side=side; }

    static void validate(PlainSelect root, PlainSelect main, String side) {
        var check=new GroupedIn(side);
        // Only the business SELECT can grant access, not the surrounding orig/dest or result_q wrappers.
        leaves(main.getWhere(), outer -> {
            if (outer instanceof ExistsExpression exists && exists.getRightExpression() instanceof ParenthesedSelect sub
                    && sub.getWithItemsList()==null && sub.getSelect() instanceof PlainSelect filter) {
                check.allowed.add(sub);
                leaves(filter.getWhere(), leaf -> {
                    if (leaf instanceof InExpression in && in.getRightExpression() instanceof Select)
                        check.allowMembership(filter,in);
                    else if (leaf instanceof ComparisonOperator comparison && COMPARISONS.contains(comparison.getStringExpression()))
                        check.allowLookup(comparison);
                });
            }
        });
        if (!check.filters.isEmpty()) {
            // Permit only the known wrappers, filter clauses and existing right-hand joins.
            var layer=root;
            while (layer.getFromItem() instanceof ParenthesedSelect wrapper) {
                check.allowed.add(wrapper);
                layer=(PlainSelect)wrapper.getSelect();
            }
            if (main.getJoins()!=null) for (var join : main.getJoins())
                if (join.getRightItem() instanceof ParenthesedSelect right) check.allowed.add(right);
        }
        check.getTables((Statement)root);
    }

    private static void leaves(Expression expr, Consumer<Expression> consumer) {
        if (expr instanceof Parenthesis group) leaves(group.getExpression(),consumer);
        else if (expr instanceof NotExpression not) leaves(not.getExpression(),consumer);
        else if (expr instanceof AndExpression || expr instanceof OrExpression) {
            var binary=(BinaryExpression)expr;
            leaves(binary.getLeftExpression(),consumer);
            leaves(binary.getRightExpression(),consumer);
        } else if (expr!=null) consumer.accept(expr);
    }

    @Override public void visit(PlainSelect select) {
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
        boolean previous=inValues;
        inValues=previous || !(in.getRightExpression() instanceof Select);
        super.visit(in);
        inValues=previous;
    }

    @Override public void visit(ParenthesedSelect sub) {
        if (inValues || !filters.isEmpty() && !allowed.contains(sub))
            throw invalid("分组 IN 和常量列表中不能再嵌套其他查询");
        super.visit(sub);
    }

    @Override public void visit(Function function) {
        if (inFilter && AGGREGATES.contains(function.getName().toUpperCase(Locale.ROOT)) && !allowed.contains(function))
            throw invalid("EXISTS 内只允许分组 IN 的 HAVING 使用 COUNT(*) 或 COUNT(1)");
        super.visit(function);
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
                && sub.getSelect() instanceof PlainSelect q && simple(q) && q.getJoins()==null
                && q.getSelectItems().size()==1 && q.getGroupBy()==null && q.getHaving()==null) {
            var result=unwrap(q.getSelectItem(0).getExpression());
            if ((result instanceof Addition || result instanceof Subtraction) && result instanceof BinaryExpression date
                    && date.getRightExpression() instanceof IntervalExpression interval
                    && interval.getParameter()!=null && interval.getParameter().startsWith("'"))
                result=unwrap(date.getLeftExpression());
            if (result instanceof Column column && (owner(column)==null || owner(column).equals(alias(q.getFromItem()))))
                allowed.add(sub);
        }
    }

    private void allowMembership(PlainSelect filter, InExpression in) {
        Expression inner=in.getRightExpression();
        while (inner instanceof ParenthesedSelect sub && sub.getWithItemsList()==null
                && sub.getOrderByElements()==null && sub.getLimit()==null && sub.getOffset()==null && sub.getFetch()==null) {
            allowed.add(sub);
            inner=sub.getSelect();
        }
        if (in.isNot() || in.isGlobal() || !(unwrap(in.getLeftExpression()) instanceof Column)
                || !(inner instanceof PlainSelect query))
            throw invalid("仅支持 EXISTS / NOT EXISTS 的 WHERE 中使用单列分组 IN 子查询");
        var projection=filter.getSelectItems().get(0);
        if (!simple(filter) || filter.getGroupBy()!=null || filter.getHaving()!=null
                || filter.getSelectItems().size()!=1 || projection.getAlias()!=null
                || !(star(projection.getExpression()) || one(projection.getExpression())))
            throw invalid("EXISTS 内层须使用 SELECT 1 或 SELECT * 关联基础表");
        checkGrouping(query);
        filters.add(filter);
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
                || !sameColumn(query,selected,grouped))
            throw invalid("IN 子查询须从基础表选一列，并按该列 GROUP BY");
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
            && q.getQualify()==null && (q.getWindowDefinitions()==null || q.getWindowDefinitions().isEmpty())
            && physical(q.getFromItem()) && (q.getJoins()==null || q.getJoins().stream().allMatch(j -> physical(j.getRightItem())));
    }

    private static boolean physical(FromItem item) {
        return item instanceof Table table && table.getNameParts().size()==1
            && (table.getAlias()==null || table.getAlias().getAliasColumns()==null);
    }

    private static boolean sameColumn(PlainSelect q, Column selected, Column grouped) {
        if (!name(selected.getColumnName()).equals(name(grouped.getColumnName()))) return false;
        var aliases=new HashSet<String>();
        aliases.add(alias(q.getFromItem()));
        if (q.getJoins()!=null) q.getJoins().forEach(j -> aliases.add(alias(j.getRightItem())));
        String left=owner(selected), right=owner(grouped);
        return (left==null || aliases.contains(left)) && (right==null || aliases.contains(right))
            && (left==null || right==null || left.equals(right));
    }

    private static String alias(FromItem item) {
        return name(item.getAlias()==null ? ((Table)item).getName() : item.getAlias().getName());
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
        return value instanceof LongValue n && "1".equals(n.getStringValue());
    }

    private static boolean star(Expression value) {
        return value.getClass()==AllColumns.class && value instanceof AllColumns star
            && star.getExceptColumns()==null && star.getReplaceExpressions()==null;
    }

    private ApiException invalid(String message) {
        return ApiException.badRequest("INVALID_CONFIGURATION_SQL",side+" SQL "+message);
    }
}
