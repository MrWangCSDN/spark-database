package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.configuration.RecordQueryMapping.Lookup;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

record RecordQuerySnapshot(List<Field> fields, Side origin, Side destination) {
    private static final int RAW_KEY_BYTES = 16 * 1024;
    private static final int QUERY_FIELD_BYTES = 64 * 1024;
    private static final String UNAVAILABLE = "此结果缺少可信的查询快照，请重新核对";

    record Field(String name, String label, boolean key, int originPosition, int destinationPosition) {}
    record Column(String label, int jdbcType, String typeName) {}
    record Side(String source, String sql, String fingerprint, List<Column> columns,
                boolean explicitLookup, Lookup lookup) {
        Column column(Field field, boolean origin) {
            return columns.get((origin ? field.originPosition() : field.destinationPosition()) - 1);
        }
    }
    record Key(Field field, String originRawValue, String destinationRawValue) {}
    record Sample(List<Key> keys, Set<String> queryFields) {}

    List<Field> keys() {
        return fields.stream().filter(Field::key).toList();
    }

    List<String> decimalFields(boolean originSide) {
        Side side = originSide ? origin : destination;
        return fields.stream().filter(field -> !field.key()).filter(field -> {
            int type = side.column(field, originSide).jdbcType();
            return type == Types.DECIMAL || type == Types.NUMERIC;
        }).map(Field::name).toList();
    }

    static RecordQuerySnapshot parse(ObjectMapper json, String text) {
        if (text == null || text.length() > 2 * 1024 * 1024) return null;
        try {
            var root = read(json,text);
            if (!root.isObject() || requiredInt(root,"version") != 1)
                return null;
            Side origin = side(root.path("origin"));
            Side destination = side(root.path("destination"));
            var fields = new ArrayList<Field>();
            var names = new HashSet<String>();
            var origins = new HashSet<Integer>();
            var destinations = new HashSet<Integer>();
            var fieldData = root.path("fields");
            if (!fieldData.isArray()) return null;
            for (JsonNode field : fieldData) {
                String name = requiredText(field,"name");
                String label = requiredText(field,"label");
                boolean key = requiredBoolean(field,"key");
                if (!Set.of("1","2","3","4").contains(requiredText(field,"comparisonType"))) return null;
                int oldPosition = requiredInt(field,"originPosition");
                int newPosition = requiredInt(field,"destinationPosition");
                if (!names.add(name.toLowerCase(Locale.ROOT)) || oldPosition < 1 || newPosition < 1
                    || oldPosition > origin.columns().size() || newPosition > destination.columns().size()
                    || !origins.add(oldPosition) || !destinations.add(newPosition)) return null;
                fields.add(new Field(name,label,key,oldPosition,newPosition));
            }
            if (fields.stream().noneMatch(Field::key)) return null;
            return new RecordQuerySnapshot(List.copyOf(fields),origin,destination);
        } catch (IOException | IllegalArgumentException error) {
            return null;
        }
    }

    Sample sample(ObjectMapper json, String detail) {
        try {
            var root = read(json,detail);
            if (!root.isObject() || !requiredBoolean(root,"rawKeysAvailable")) throw invalid();
            var savedKeys = root.path("keys");
            var fields = keys();
            if (!savedKeys.isArray() || savedKeys.size() != fields.size()) throw invalid();
            var keys = new ArrayList<Key>();
            int bytes = 0;
            for (int i=0;i<fields.size();i++) {
                JsonNode key = savedKeys.get(i);
                Field field = fields.get(i);
                if (!field.name().equals(requiredText(key,"name")) || !field.label().equals(requiredText(key,"label"))) throw invalid();
                nullableText(key,"value");
                String origin = nullableText(key,"originRawValue");
                String destination = nullableText(key,"destinationRawValue");
                bytes += utf8Bytes(origin) + utf8Bytes(destination);
                if (bytes > RAW_KEY_BYTES) throw invalid();
                keys.add(new Key(field,origin,destination));
            }
            return new Sample(List.copyOf(keys),queryFields(root));
        } catch (IOException | IllegalArgumentException error) {
            throw ApiException.unprocessable("KEY_LOOKUP_UNAVAILABLE","此样本缺少完整的原始业务键，请重新核对",null);
        }
    }

    private Set<String> queryFields(JsonNode root) {
        var flag = root.path("queryFieldsAvailable");
        var array = root.path("queryFields");
        if (!flag.isBoolean() || !flag.booleanValue() || !array.isArray() || array.isEmpty()) return null;
        var validNames = new HashSet<String>();
        fields.forEach(field -> validNames.add(field.name()));
        var names = new HashSet<String>();
        int bytes = 0;
        for (JsonNode name : array) {
            if (!name.isTextual() || !validNames.contains(name.textValue()) || !names.add(name.textValue())) return null;
            bytes += utf8Bytes(name.textValue());
            if (bytes > QUERY_FIELD_BYTES) return null;
        }
        return Set.copyOf(names);
    }

    private static Side side(JsonNode node) {
        String source = requiredText(node,"source");
        String sql = requiredText(node,"sql");
        String fingerprint = requiredText(node,"endpointFingerprint");
        if (!sql.equals("SELECT * FROM " + source) || !fingerprint.matches("[0-9a-f]{64}")) throw invalid();
        var array = node.path("columns");
        if (!array.isArray() || array.isEmpty()) throw invalid();
        var columns = new ArrayList<Column>();
        for (var column : array) {
            columns.add(new Column(requiredText(column,"label"),requiredInt(column,"jdbcType"),requiredText(column,"typeName")));
        }
        JsonNode mapping = node.get("lookup");
        boolean explicit = mapping != null && !mapping.isNull();
        Lookup lookup = explicit ? lookup(mapping) : null;
        return new Side(source,sql,fingerprint,List.copyOf(columns),explicit,lookup);
    }

    private static Lookup lookup(JsonNode mapping) {
        try {
            String table = requiredText(mapping,"table");
            JsonNode names = mapping.path("keys");
            if (!names.isObject()) return null;
            var keys = new LinkedHashMap<String,String>();
            var entries = names.fields();
            while (entries.hasNext()) {
                Map.Entry<String,JsonNode> entry = entries.next();
                if (!entry.getValue().isTextual()) return null;
                keys.put(entry.getKey(),entry.getValue().textValue());
            }
            return new Lookup(table,Map.copyOf(keys));
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    static JsonNode read(ObjectMapper json, String value) throws IOException {
        if (value == null) throw invalid();
        return json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(value);
    }

    static String requiredText(JsonNode parent, String name) {
        var value = parent.path(name);
        if (!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }

    private static String nullableText(JsonNode parent, String name) {
        var value = parent.path(name);
        if (value.isNull()) return null;
        if (!value.isTextual() || !StandardCharsets.UTF_8.newEncoder().canEncode(value.textValue())) throw invalid();
        return value.textValue();
    }

    private static boolean requiredBoolean(JsonNode parent, String name) {
        var value = parent.path(name);
        if (!value.isBoolean()) throw invalid();
        return value.booleanValue();
    }

    private static int requiredInt(JsonNode parent, String name) {
        var value = parent.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw invalid();
        return value.intValue();
    }

    static int utf8Bytes(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    static String unavailableReason() { return UNAVAILABLE; }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid record query snapshot");
    }
}
