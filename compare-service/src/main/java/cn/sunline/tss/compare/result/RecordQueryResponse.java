package cn.sunline.tss.compare.result;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

record RecordQueryResponse(String queriedAt, boolean allFields, boolean queryAllColumns, List<Side> sides) {
    record Parameter(String type, String value) {}
    record Column(String name, String type, boolean different) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Side(String side, Long databaseId, String databaseName, String sql,
                List<Parameter> parameters, List<Column> columns, List<List<String>> rows,
                boolean hasMore, boolean truncated, String errorCode, String errorMessage) {}
}
