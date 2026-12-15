package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/** Check a complete rule against one immutable result schema, never against the current SQL. */
record ArchiveRuleCheck(FilterRule rule, FilterExpression condition, Set<String> targets) {
    private static final String CONTEXT_ERROR = "ARCHIVE_CONTEXT_UNAVAILABLE";
    private static final String INCOMPATIBLE = "FILTER_EXPRESSION_INVALID";
    private static final Set<String> FIELD_TYPES = Set.of("1","2","3","4");

    static ArchiveRuleCheck check(FilterRule rule, List<FilterExpression.Field> fields) {
        var reasons = new ArrayList<String>();
        FilterExpression condition = null;
        Set<String> targets = Set.of();
        try {
            condition = FilterExpression.compile(rule.conditionSql(), fields);
        } catch (ApiException problem) {
            if (!INCOMPATIBLE.equals(problem.code())) throw problem;
            reasons.add(problem.getMessage());
        }
        try {
            targets = DifferenceRules.resolve(rule.fields(), fields, INCOMPATIBLE);
        } catch (ApiException problem) {
            if (!INCOMPATIBLE.equals(problem.code())) throw problem;
            reasons.add(problem.getMessage());
        }
        if (reasons.isEmpty()) return new ArchiveRuleCheck(rule, condition, targets);
        return new ArchiveRuleCheck(rule.skipped("本轮结果中" + String.join("。", reasons)), null, Set.of());
    }

    static List<FilterExpression.Field> readFields(FilterStore store,String context) {
        JsonNode node=store.tree(context,CONTEXT_ERROR), fields=node.path("fields");
        JsonNode version=node.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue()!=1 || !fields.isArray() || fields.isEmpty())
            throw FilterStore.corrupt(CONTEXT_ERROR);
        var names=new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var result=new ArrayList<FilterExpression.Field>();
        for (JsonNode field:fields) {
            JsonNode name=field.path("name"), type=field.path("comparisonType");
            if (!name.isTextual() || name.textValue().isBlank() || !type.isTextual() ||
                !FIELD_TYPES.contains(type.textValue()) || !names.add(name.textValue()))
                throw FilterStore.corrupt(CONTEXT_ERROR);
            result.add(new FilterExpression.Field(name.textValue(),type.textValue()));
        }
        return List.copyOf(result);
    }
}
