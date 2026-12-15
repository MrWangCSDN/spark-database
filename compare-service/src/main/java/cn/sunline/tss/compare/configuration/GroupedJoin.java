package cn.sunline.tss.compare.configuration;

import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Only qualified aggregate outputs of a single grouped detail table may enter a main-table calculation. */
final class GroupedJoin {
    private static final Set<String> AGGREGATES = Set.of("SUM","COUNT","AVG","MIN","MAX");

    private GroupedJoin() {}

    static Map<String,Set<String>> totals(PlainSelect layer, UnaryOperator<String> identifier) {
        if (layer.getJoins()==null) return Map.of();
        var result = new HashMap<String,Set<String>>();
        for (Join join : layer.getJoins()) {
            if (!(join.getRightItem() instanceof ParenthesedSelect nested)
                    || join.isSimple() || join.isNatural() || join.isRight() || join.isFull() || join.isCross()
                    || join.isStraight() || join.isApply() || join.isSemi() || join.isGlobal() || join.isWindowJoin()
                    || nested instanceof LateralSubSelect || nested.getPivot()!=null || nested.getUnPivot()!=null
                    || join.getOnExpressions().isEmpty() || nested.getAlias()==null
                    || nested.getAlias().getAliasColumns()!=null || nested.getWithItemsList()!=null
                    || !(nested.getSelect() instanceof PlainSelect query)) continue;
            var names = aggregateNames(query,identifier);
            if (!names.isEmpty()) result.put(identifier.apply(nested.getAlias().getName()),names);
        }
        return result;
    }

    // Other join shapes retain their original filter-only behavior. Never infer a total from its name.
    private static Set<String> aggregateNames(PlainSelect query, UnaryOperator<String> identifier) {
        var group=query.getGroupBy();
        if (!(query.getFromItem() instanceof Table base) || query.getJoins()!=null || query.getWithItemsList()!=null
                || base.getAlias()!=null && base.getAlias().getAliasColumns()!=null
                || query.getLimit()!=null || query.getFetch()!=null || query.getOffset()!=null || query.getTop()!=null
                || query.getDistinct()!=null || query.getOrderByElements()!=null || query.getHaving()!=null
                || group==null || group.getGroupByExpressionList()==null || group.getGroupByExpressionList().isEmpty()
                || group.isMysqlWithRollup() || group.getGroupingSets()!=null && !group.getGroupingSets().isEmpty()
                || nestedExpression(query.getWhere())) return Set.of();
        var keys=new HashSet<String>();
        for (var key : group.getGroupByExpressionList()) {
            if (!(key instanceof Column column)) return Set.of();
            keys.add(identifier.apply(column.getColumnName()));
        }
        var outputs=new HashSet<String>();
        var aggregates=new HashSet<String>();
        for (var item : query.getSelectItems()) {
            String name=item.getAlias()==null ? null : identifier.apply(item.getAlias().getName());
            if (item.getExpression() instanceof Function function && name!=null
                    && AGGREGATES.contains(function.getName().toUpperCase(Locale.ROOT)) && !nestedExpression(function)) {
                aggregates.add(name);
            } else if (item.getExpression() instanceof Column column && keys.contains(identifier.apply(column.getColumnName()))) {
                if (name==null) name=identifier.apply(column.getColumnName());
            } else return Set.of();
            if (!outputs.add(name)) return Set.of();
        }
        return aggregates;
    }

    private static boolean nestedExpression(Expression expression) {
        if (expression==null) return false;
        var visitor=new ExpressionVisitorAdapter() {
            boolean nested;
            @Override public void visit(ParenthesedSelect select) { nested=true; }
            @Override public void visit(Select select) { nested=true; }
            @Override public void visit(AnalyticExpression window) { nested=true; }
        };
        expression.accept(visitor);
        return visitor.nested;
    }
}
