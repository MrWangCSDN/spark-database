package cn.sunline.tss.compare.filter;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record FilterRule(String ruleId,String name,String conditionSql,String action,List<String> fields,boolean enabled,
                  List<Long> configurationIds,long version,String createdAt,String updatedAt,
                  @JsonInclude(JsonInclude.Include.NON_NULL) String invalidReason) {
    public FilterRule(String ruleId,String name,String conditionSql,String action,List<String> fields,boolean enabled,
                      List<Long> configurationIds,long version,String createdAt,String updatedAt) {
        this(ruleId,name,conditionSql,action,fields,enabled,configurationIds,version,createdAt,updatedAt,null);
    }

    FilterRule skipped(String reason) {
        return new FilterRule(ruleId,name,conditionSql,action,fields,enabled,configurationIds,version,createdAt,updatedAt,reason);
    }

    public FilterRule {
        fields = List.copyOf(fields);
        configurationIds = List.copyOf(configurationIds);
    }
}
