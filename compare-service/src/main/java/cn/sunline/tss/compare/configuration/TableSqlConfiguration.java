package cn.sunline.tss.compare.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;

public record TableSqlConfiguration(long origDatabaseId,long destDatabaseId,String origSql,String destSql,
                                    @JsonInclude(JsonInclude.Include.NON_NULL) RecordQueryMapping recordQuery) {
    public TableSqlConfiguration(long origDatabaseId,long destDatabaseId,String origSql,String destSql) {
        this(origDatabaseId,destDatabaseId,origSql,destSql,null);
    }
}
