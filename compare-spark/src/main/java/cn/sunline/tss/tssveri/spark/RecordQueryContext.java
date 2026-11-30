package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.sql.Row;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.sunline.tss.tssveri.spark.SparkHandlerTable.*;

/** The result's versioned SQL source and field bindings, independent of later configuration edits. */
record RecordQueryContext(int version,List<Field> fields,Side origin,Side destination) {
    private static final ObjectMapper JSON=new ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Lookup INVALID_LOOKUP=new Lookup("",Map.of());

    record Field(String name,String label,boolean key,String comparisonType,int originPosition,int destinationPosition) {
        static Field from(Row row) {
            String name=row.getAs("FIELD_NAME");
            return new Field(name,SampleRow.fieldLabel(name,row.getAs("FIELD_MEMO")),"1".equals(row.getAs("FIELD_INDEX_FLAG")),
                row.getAs("FIELD_TYPE"),((Number)row.getAs(FIELD_OLD_INDEX)).intValue(),((Number)row.getAs(FIELD_NEW_INDEX)).intValue());
        }
    }
    record Side(String source,String sql,String endpointFingerprint,List<QueryFieldResolver.Column> columns,
                @JsonInclude(JsonInclude.Include.NON_NULL) Lookup lookup) {
        static Side from(String source,String driver,String url,String user,List<QueryFieldResolver.Column> columns,Lookup lookup) {
            return new Side(source,"SELECT * FROM "+source,fingerprint(driver,url,user),columns,lookup);
        }
    }
    record Lookup(String table,Map<String,String> keys) {}

    static String freeze(String[] args,List<Row> fields,List<QueryFieldResolver.Column> originColumns,
                         List<QueryFieldResolver.Column> destinationColumns,String recordQueryConfig) throws JsonProcessingException {
        JsonNode mappings=readMappings(recordQueryConfig);
        var origin=Side.from(args[OLD_TABLE_INDEX],args[OLD_DRIVER_INDEX],args[OLD_URL_INDEX],args[OLD_USER_INDEX],originColumns,lookup(mappings,"origin"));
        var destination=Side.from(args[NEW_TABLE_INDEX],args[NEW_DRIVER_INDEX],args[NEW_URL_INDEX],args[NEW_USER_INDEX],destinationColumns,lookup(mappings,"destination"));
        return JSON.writeValueAsString(new RecordQueryContext(1,fields.stream().map(Field::from).toList(),origin,destination));
    }

    private static JsonNode readMappings(String config) {
        if(config==null || config.isBlank()) return null;
        try {
            return JSON.readTree(config);
        } catch(JsonProcessingException ignored) {
            return JSON.nullNode();
        }
    }

    private static Lookup lookup(JsonNode mappings,String side) {
        if(mappings==null) return null;
        // Preserve an unusable explicit mapping as such, so the query service won't auto-select a table.
        if(!mappings.isObject()) return INVALID_LOOKUP;
        JsonNode mapping=mappings.path(side);
        if(mapping.isMissingNode() || mapping.isNull()) return null;
        JsonNode table=mapping.path("table");
        JsonNode keys=mapping.path("keys");
        if(!table.isTextual() || !keys.isObject()) return INVALID_LOOKUP;
        Map<String,String> columns=new LinkedHashMap<>();
        var entries=keys.fields();
        while(entries.hasNext()) {
            var entry=entries.next();
            if(!entry.getValue().isTextual()) return INVALID_LOOKUP;
            columns.put(entry.getKey(),entry.getValue().textValue());
        }
        return new Lookup(table.textValue(),columns);
    }

    private static String fingerprint(String driver,String url,String user) {
        try {
            byte[] endpoint=(driver+'\n'+url+'\n'+user).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(endpoint));
        } catch(NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable",e);
        }
    }
}
