package cn.sunline.tss.compare.filter;

import java.util.List;

public record FilterRule(String ruleId,String name,String conditionSql,String action,List<String> fields,boolean enabled,
                  List<Long> configurationIds,long version,String createdAt,String updatedAt) {
    public FilterRule {
        fields = List.copyOf(fields);
        configurationIds = List.copyOf(configurationIds);
    }
}
