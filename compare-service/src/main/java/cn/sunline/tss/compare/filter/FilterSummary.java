package cn.sunline.tss.compare.filter;

import java.util.List;
import java.util.Map;

public record FilterSummary(String filterId,String archiveRunId,String state,String createdAt,String completedAt,
                     long originalOnlyOriginCount,long originalOnlyDestinationCount,long originalDifferentCount,
                     long remainingOnlyOriginCount,long remainingOnlyDestinationCount,long remainingDifferentCount,
                     long originalDuplicateCount,long remainingDuplicateCount,
                     long hitRowCount,long excludedRowCount,Map<String,Long> fieldCounts,List<FilterRule> rules,List<RuleHit> ruleHits) {
    public record RuleHit(String ruleId,String name,long matchedRows) {}
}
