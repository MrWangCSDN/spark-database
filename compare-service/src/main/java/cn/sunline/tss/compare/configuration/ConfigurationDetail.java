package cn.sunline.tss.compare.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record ConfigurationDetail(BasicConfiguration basic,TableSqlConfiguration tableSql,List<FieldRule> fields,
                                  @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean recordQueryInvalid) {
    public ConfigurationDetail(BasicConfiguration basic,TableSqlConfiguration tableSql,List<FieldRule> fields) {
        this(basic,tableSql,fields,false);
    }
}
