package cn.sunline.tss.compare.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Optional per-side physical table and mapping of configured key names to physical columns. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RecordQueryMapping(Lookup origin, Lookup destination) {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]{0,127}");

    public boolean validFor(Set<String> keyNames) {
        return (origin == null || origin.validFor(keyNames))
            && (destination == null || destination.validFor(keyNames));
    }

    public record Lookup(String table, Map<String,String> keys) {
        public boolean validFor(Set<String> keyNames) {
            if (table == null || keys == null || keyNames.isEmpty() || !keys.keySet().equals(keyNames)) return false;
            String[] parts = table.split("\\.",-1);
            if (parts.length > 3) return false;
            for (String part : parts) {
                if (!identifier(part)) return false;
            }
            Set<String> columns = new HashSet<>();
            for (String column : keys.values()) {
                if (!identifier(column) || !columns.add(column.toLowerCase(Locale.ROOT))) return false;
            }
            return true;
        }

        private static boolean identifier(String value) {
            return value != null && IDENTIFIER.matcher(value).matches();
        }
    }
}
