package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.KeyOption;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

import static cn.sunline.tss.compare.configuration.ConfigurationQuery.unquote;
import static cn.sunline.tss.compare.configuration.ConfigurationSqlInspector.TIMEOUT_SECONDS;

final class ConfigurationTableKeys {
    private record Relation(String catalog, String schema, String name) {}

    static List<KeyOption> read(Connection connection, ConfigurationQuery query, String product, boolean mysql)
            throws SQLException {
        var metadata = connection.getMetaData();
        var table = relation(connection,metadata,query,mysql);
        if (!mysql && (product.contains("postgres") || product.contains("gauss"))) return postgresKeys(connection,table);
        return jdbcKeys(metadata,table);
    }

    // JDBC getIndexInfo includes INCLUDE columns and can return SQL text for expression keys.
    // Use the index attribute position, then map its attnum back to the physical table (which may have dropped columns).
    private static List<KeyOption> postgresKeys(Connection connection, Relation table) throws SQLException {
        String sql = """
            SELECT idx.relname AS key_name, part.attnum AS key_position, col.attname AS column_name, i.*
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class t ON t.oid=i.indrelid
            JOIN pg_catalog.pg_namespace ns ON ns.oid=t.relnamespace
            JOIN pg_catalog.pg_class idx ON idx.oid=i.indexrelid
            JOIN pg_catalog.pg_attribute part ON part.attrelid=idx.oid AND part.attnum>0
            JOIN pg_catalog.pg_attribute col ON col.attrelid=t.oid AND col.attnum=i.indkey[part.attnum-1]
            WHERE ns.nspname=? AND t.relname=? AND i.indisunique AND i.indisvalid AND i.indisready
              AND i.indpred IS NULL AND i.indexprs IS NULL AND NOT col.attisdropped
            ORDER BY i.indisprimary DESC, idx.relname, part.attnum
            """;
        var grouped = new LinkedHashMap<String,KeyColumns>();
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.setString(1,table.schema());
            statement.setString(2,table.name());
            try (var rows = statement.executeQuery()) {
                // Older openGauss/PostgreSQL catalogs only expose indnatts.
                var columns = rows.getMetaData();
                String count = "indnatts";
                for (int i=1;i<=columns.getColumnCount();i++) {
                    if ("indnkeyatts".equalsIgnoreCase(columns.getColumnLabel(i))) count="indnkeyatts";
                }
                while (rows.next()) {
                    var key = grouped.computeIfAbsent(rows.getString("key_name"), ignored -> new KeyColumns());
                    key.primary = rows.getBoolean("indisprimary");
                    key.expected = rows.getInt(count);
                    int position = rows.getInt("key_position");
                    if (position<=key.expected) key.add(position,rows.getString("column_name"));
                }
            }
        }
        var keys = new ArrayList<KeyOption>();
        grouped.forEach((name,key) -> {
            if (key.complete() && key.parts.size()==key.expected)
                keys.add(new KeyOption(key.primary ? "PRIMARY_KEY" : "UNIQUE_INDEX", name, key.columns()));
        });
        return keys;
    }

    private static Relation relation(Connection connection, DatabaseMetaData metadata, ConfigurationQuery query,
                                     boolean mysql) throws SQLException {
        String table = storedName(metadata,query.table().getName());
        String namespace = query.table().getSchemaName();
        if (namespace!=null) namespace = storedName(metadata,namespace);
        if (mysql) return new Relation(namespace==null ? connection.getCatalog() : namespace,null,table);
        if (namespace==null) namespace = connection.getSchema();
        if (namespace==null || namespace.isBlank()) throw new SQLException("No active schema");
        return new Relation(connection.getCatalog(),namespace,table);
    }

    private static String storedName(DatabaseMetaData metadata, String identifier) throws SQLException {
        if (!identifier.equals(unquote(identifier))) return unquote(identifier);
        if (metadata.storesUpperCaseIdentifiers()) return identifier.toUpperCase(Locale.ROOT);
        if (metadata.storesLowerCaseIdentifiers()) return identifier.toLowerCase(Locale.ROOT);
        return identifier;
    }

    private static List<KeyOption> jdbcKeys(DatabaseMetaData metadata, Relation table) throws SQLException {
        var options = new ArrayList<KeyOption>();
        var primary = new KeyColumns();
        String name = null;
        try (var rows=metadata.getPrimaryKeys(table.catalog(),table.schema(),table.name())) {
            while (rows.next()) {
                name = rows.getString("PK_NAME");
                primary.add(rows.getInt("KEY_SEQ"),rows.getString("COLUMN_NAME"));
            }
        }
        if (primary.complete()) options.add(new KeyOption("PRIMARY_KEY",name==null?"PRIMARY":name,primary.columns()));
        var indexes = new TreeMap<String,KeyColumns>();
        try (var rows=metadata.getIndexInfo(table.catalog(),table.schema(),table.name(),true,true)) {
            while (rows.next()) {
                String indexName = rows.getString("INDEX_NAME");
                if (indexName==null || rows.getShort("TYPE")==DatabaseMetaData.tableIndexStatistic) continue;
                var index = indexes.computeIfAbsent(indexName, ignored -> new KeyColumns());
                String condition = rows.getString("FILTER_CONDITION");
                if (rows.getBoolean("NON_UNIQUE") || rows.wasNull()
                        || condition!=null && !condition.isBlank()) index.invalid=true;
                index.add(rows.getInt("ORDINAL_POSITION"),rows.getString("COLUMN_NAME"));
            }
        }
        indexes.forEach((indexName,index) -> {
            if (index.complete()) options.add(new KeyOption("UNIQUE_INDEX",indexName,index.columns()));
        });
        return options;
    }

    private static final class KeyColumns {
        private final TreeMap<Integer,String> parts = new TreeMap<>();
        private boolean invalid;
        private boolean primary;
        private int expected;

        void add(int position, String name) {
            if (name==null || name.isBlank() || position<1 || parts.putIfAbsent(position,name)!=null) invalid=true;
        }

        boolean complete() {
            return !invalid && !parts.isEmpty() && parts.size()==parts.lastKey();
        }

        List<String> columns() {
            return List.copyOf(parts.values());
        }
    }
}
