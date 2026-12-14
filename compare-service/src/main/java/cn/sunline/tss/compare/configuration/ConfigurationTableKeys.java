package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.KeyOption;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.TreeMap;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlInspector.TIMEOUT_SECONDS;

final class ConfigurationTableKeys {
    private record Relation(String catalog, String schema, String name) {}

    static List<KeyOption> read(Connection connection, ConfigurationQuery query, String product, boolean mysql,
                                UnaryOperator<String> identifier) throws SQLException {
        String name = identifier.apply(query.table().getName());
        String namespace = query.table().getSchemaName();
        if (namespace!=null) namespace = identifier.apply(namespace);
        if (!mysql && (product.contains("postgres") || product.contains("gauss"))) {
            return postgresKeys(connection,namespace,name);
        }
        String catalog = connection.getCatalog();
        if (mysql) {
            if (namespace!=null) catalog=namespace;
            namespace=null;
        } else if (namespace==null) {
            namespace=connection.getSchema();
            if (namespace==null || namespace.isBlank()) throw new SQLException("No active schema");
        }
        return jdbcKeys(connection.getMetaData(),new Relation(catalog,namespace,name));
    }

    // JDBC getIndexInfo includes INCLUDE columns and can return SQL text for expression keys.
    // Use the index attribute position, then map its attnum back to the physical table (which may have dropped columns).
    private static List<KeyOption> postgresKeys(Connection connection, String schema, String table) throws SQLException {
        // current_schema() can be earlier on the search path than the table the query actually reads.
        String visibility = schema==null ? "pg_catalog.pg_table_is_visible(t.oid)" : "ns.nspname=?";
        String sql = """
            SELECT idx.relname AS key_name, part.attnum AS key_position, col.attname AS column_name, i.*
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class t ON t.oid=i.indrelid
            JOIN pg_catalog.pg_namespace ns ON ns.oid=t.relnamespace
            JOIN pg_catalog.pg_class idx ON idx.oid=i.indexrelid
            JOIN pg_catalog.pg_attribute part ON part.attrelid=idx.oid AND part.attnum>0
            JOIN pg_catalog.pg_attribute col ON col.attrelid=t.oid AND col.attnum=i.indkey[part.attnum-1]
            WHERE t.relname=? AND %s AND i.indisunique AND i.indisvalid AND i.indisready
              AND i.indpred IS NULL AND i.indexprs IS NULL AND NOT col.attisdropped
            ORDER BY i.indisprimary DESC, idx.relname, part.attnum
            """.formatted(visibility);
        var grouped = new LinkedHashMap<String,KeyColumns>();
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.setString(1,table);
            if (schema!=null) statement.setString(2,schema);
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
