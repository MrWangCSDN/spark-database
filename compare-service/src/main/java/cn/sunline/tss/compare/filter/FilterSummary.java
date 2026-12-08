package cn.sunline.tss.compare.filter;

import java.util.List;
import java.util.Map;

public record FilterSummary(String filterId,String archiveRunId,String state,String createdAt,String completedAt,
                     long originalOnlyOriginCount,long originalOnlyDestinationCount,long originalDifferentCount,
                     long remainingOnlyOriginCount,long remainingOnlyDestinationCount,long remainingDifferentCount,
                     long originalDuplicateCount,long remainingDuplicateCount,
                     long hitRowCount,long excludedRowCount,Map<String,Long> fieldCounts,List<FilterRule> rules,List<RuleHit> ruleHits) {
    public record RuleHit(String ruleId,String name,long matchedRows) {}

    public long sampleCount(String type,String view) {
        return switch(type) {
            case "2" -> countForView(originalOnlyDestinationCount,remainingOnlyDestinationCount,view);
            case "3" -> countForView(originalOnlyOriginCount,remainingOnlyOriginCount,view);
            case "4" -> countForView(originalDifferentCount,remainingDifferentCount,view);
            case "5" -> countForView(originalDuplicateCount,remainingDuplicateCount,view);
            default -> throw new IllegalArgumentException("未知差异类型");
        };
    }
    private static long countForView(long original,long remaining,String view) {
        return switch(view) {
            case "remaining" -> remaining;
            case "excluded" -> original-remaining;
            case "all" -> original;
            default -> throw new IllegalArgumentException("未知过滤视图");
        };
    }
}
