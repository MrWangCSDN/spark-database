package cn.sunline.tss.compare.filter;

import java.util.List;
import java.util.Map;

record FilterSummary(String filterId,String archiveRunId,String state,String createdAt,String completedAt,
                     long originalOnlyOriginCount,long originalOnlyDestinationCount,long originalDifferentCount,
                     long remainingOnlyOriginCount,long remainingOnlyDestinationCount,long remainingDifferentCount,
                     long hitRowCount,long excludedRowCount,Map<String,Long> fieldCounts,List<FilterRule> rules,List<RuleHit> ruleHits) {
    record RuleHit(String ruleId,String name,long matchedRows) {}
}
