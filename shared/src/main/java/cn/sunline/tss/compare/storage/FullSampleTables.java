package cn.sunline.tss.compare.storage;

import java.sql.*;
import java.util.*;

/** JDBC-only storage contract compiled into both the service and the standalone Spark job. */
public final class FullSampleTables {
    private static final String ARCHIVE="TSS_BCOMP_FULL_ARCHIVE_NEW";
    private static final Set<String> COLUMNS=Set.of("RUN_ID","DIFF_NO","LINE_RESULT","COMP_INDEX_STR",
        "ORIGIN_ROW_JSON","DESTINATION_ROW_JSON","FIELDS_JSON","DETAIL_JSON","PATTERN_ID");
    private FullSampleTables() {}

    public static String tableName(long configurationId) {
        if(configurationId<=0)throw new IllegalArgumentException("Full sample configuration ID must be positive");
        return "TSS_BCOMP_FD_"+configurationId;
    }
    public static String recordTable(long configurationId,int version) {
        String name=tableName(configurationId);
        return switch(version){case 0->"TSS_BCOMP_FULL_RECORD_NEW";case 1->name;
            default->throw new IllegalArgumentException("Unsupported full sample storage version");};
    }

    /** Never run DDL on a caller's publication/import transaction: MySQL DDL commits implicitly. */
    public static void ensure(Connection connection,long configurationId) throws SQLException {
        String name=tableName(configurationId);
        if(!connection.getAutoCommit())throw new SQLException("Full sample table preparation requires an independent autocommit connection");
        if(!structureReady(connection,configurationId)) {
            String text=nativeTextType(connection.getMetaData());
            String ddl="CREATE TABLE IF NOT EXISTS "+name+" ("
                +"RUN_ID VARCHAR(36) NOT NULL,DIFF_NO BIGINT NOT NULL,LINE_RESULT VARCHAR(1) NOT NULL,"
                +"COMP_INDEX_STR VARCHAR(1000),ORIGIN_ROW_JSON "+text+",DESTINATION_ROW_JSON "+text+","
                +"FIELDS_JSON "+text+" NOT NULL,DETAIL_JSON "+text+" NOT NULL,PATTERN_ID VARCHAR(64),"
                +"PRIMARY KEY(RUN_ID,DIFF_NO),FOREIGN KEY(RUN_ID) REFERENCES "+ARCHIVE+"(RUN_ID) ON DELETE CASCADE)";
            try(var statement=connection.createStatement()) {statement.execute(ddl);}
            catch(SQLException race) {
                // PostgreSQL may report a catalog unique-key race even for CREATE IF NOT EXISTS.
                try {if(!structureReady(connection,configurationId))throw race;}
                catch(SQLException invalid){if(invalid!=race)race.addSuppressed(invalid);throw race;}
            }
        }
        if(!structureReady(connection,configurationId))throw new StructureMismatch("TABLE_NOT_VISIBLE");
        ensureIndex(connection,name,configurationId);
    }

    private static String nativeTextType(DatabaseMetaData metadata) throws SQLException {
        String family=(metadata.getDatabaseProductName()+" "+metadata.getDriverName()).toLowerCase(Locale.ROOT);
        String url=Objects.toString(metadata.getURL(),"").toLowerCase(Locale.ROOT);
        return family.contains("mysql") || family.contains("gdb") || family.contains("gbase")
            || url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:gdb:") || url.startsWith("jdbc:gbase:")
            ? "LONGTEXT" : "TEXT";
    }

    public enum Readiness { READY, TABLE_NOT_VISIBLE, QUERY_INDEX }

    /** Read-only inspection. An incompatible existing table is an error. */
    public static boolean ready(Connection connection,long configurationId) throws SQLException {
        return readiness(connection, configurationId) == Readiness.READY;
    }

    public static Readiness readiness(Connection connection, long configurationId) throws SQLException {
        if (!structureReady(connection, configurationId)) return Readiness.TABLE_NOT_VISIBLE;
        return hasIndex(connection, tableName(configurationId), "TSS_FD_" + configurationId + "_K")
            ? Readiness.READY : Readiness.QUERY_INDEX;
    }
    private static boolean structureReady(Connection connection,long configurationId) throws SQLException {
        String name=tableName(configurationId);
        var metadata=connection.getMetaData();
        String nativeText=nativeTextType(metadata);
        boolean h2="H2".equalsIgnoreCase(metadata.getDatabaseProductName());
        Identity identity;
        try(var statement=connection.prepareStatement("SELECT * FROM "+name+" WHERE 1=0");var rows=statement.executeQuery()) {
            var columns=rows.getMetaData();var names=new HashSet<String>();
            for(int i=1;i<=columns.getColumnCount();i++)names.add(columns.getColumnName(i).toUpperCase(Locale.ROOT));
            if(!names.equals(COLUMNS))throw new StructureMismatch("COLUMN_SET");
            for(int i=1;i<=columns.getColumnCount();i++) {
                String column=columns.getColumnName(i).toUpperCase(Locale.ROOT);
                int nullable=columns.isNullable(i);
                boolean required=Set.of("RUN_ID","DIFF_NO","LINE_RESULT","FIELDS_JSON","DETAIL_JSON").contains(column);
                if(nullable!=ResultSetMetaData.columnNullableUnknown && (required ? nullable!=ResultSetMetaData.columnNoNulls : nullable!=ResultSetMetaData.columnNullable))throw new StructureMismatch("NULLABILITY:"+column);
                if(column.equals("DIFF_NO")&&columns.getColumnType(i)!=Types.BIGINT)throw new StructureMismatch("COLUMN_TYPE:DIFF_NO");
                Integer width=switch(column){case "RUN_ID"->36;case "LINE_RESULT"->1;case "COMP_INDEX_STR"->1000;case "PATTERN_ID"->64;default->null;};
                if(width!=null && (columns.getColumnType(i)!=Types.VARCHAR||columns.getPrecision(i)<width))throw new StructureMismatch("COLUMN_TYPE_OR_WIDTH:"+column);
                if(Set.of("ORIGIN_ROW_JSON","DESTINATION_ROW_JSON","FIELDS_JSON","DETAIL_JSON").contains(column)) {
                    String reported=columns.getColumnTypeName(i);
                    // H2 normalizes TEXT and LONGTEXT aliases to its unbounded CHARACTER VARYING.
                    boolean h2Text=h2 && "CHARACTER VARYING".equalsIgnoreCase(reported) && columns.getPrecision(i)==1_000_000_000;
                    if(!nativeText.equalsIgnoreCase(reported) && !h2Text)throw new StructureMismatch("TEXT_TYPE:"+column);
                }
            }
            identity=identity(metadata,columns,name);
        } catch(SQLException error) {
            // H2 may report a not-yet-visible table as a name candidate during concurrent creation.
            if(Set.of("42P01","42S02").contains(Objects.toString(error.getSQLState(),"")) || h2 && error.getErrorCode()==42103)return false;
            throw error;
        }
        var primary=new TreeMap<Short,String>();
        try(var rows=metadata.getPrimaryKeys(identity.catalog(),identity.schema(),identity.table())) {
            while(rows.next())primary.put(rows.getShort("KEY_SEQ"),rows.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
        }
        if(!new ArrayList<>(primary.values()).equals(List.of("RUN_ID","DIFF_NO")))throw new StructureMismatch("PRIMARY_KEY");
        Identity header;
        try(var statement=connection.prepareStatement("SELECT RUN_ID FROM "+ARCHIVE+" WHERE 1=0");var rows=statement.executeQuery()) {
            if (usesPostgresCatalog(metadata)) {
                requirePostgresArchiveForeignKey(connection, name, ARCHIVE);
                return true;
            }
            var columns=rows.getMetaData();
            header=identity(metadata,columns,ARCHIVE);
        }
        var matching=new HashSet<String>();
        var sizes=new HashMap<String,Integer>();
        try(var keys=metadata.getImportedKeys(identity.catalog(),identity.schema(),identity.table())) {
            while(keys.next()) {
                String constraint=keys.getString("FK_NAME");
                sizes.merge(constraint,1,Integer::sum);
                if(keys.getShort("KEY_SEQ")==1 && keys.getShort("DELETE_RULE")==DatabaseMetaData.importedKeyCascade
                    && "RUN_ID".equalsIgnoreCase(keys.getString("FKCOLUMN_NAME")) && "RUN_ID".equalsIgnoreCase(keys.getString("PKCOLUMN_NAME"))
                    && Objects.equals(header.table(),keys.getString("PKTABLE_NAME"))
                    && sameNamespace(header.schema(),keys.getString("FKTABLE_SCHEM"),keys.getString("PKTABLE_SCHEM"))
                    && sameNamespace(header.catalog(),keys.getString("FKTABLE_CAT"),keys.getString("PKTABLE_CAT"))) {
                    matching.add(constraint);
                }
            }
        }
        for(String constraint:matching)if(sizes.get(constraint)==1)return true;
        throw new StructureMismatch("ARCHIVE_FOREIGN_KEY");
    }

    private static boolean usesPostgresCatalog(DatabaseMetaData metadata) throws SQLException {
        String url = Objects.toString(metadata.getURL(), "").toLowerCase(Locale.ROOT);
        return url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:opengauss:")
            || url.startsWith("jdbc:gaussdb:");
    }

    private static void requirePostgresArchiveForeignKey(Connection connection, String childTable,
                                                        String archiveTable) throws SQLException {
        // regclass resolves both names on this connection's search_path, just like the application SQL.
        // JDBC imported-key names alone cannot distinguish like-named constraints in different schemas.
        String query = """
                WITH candidates AS (
                    SELECT current_database() AS db_name, current_user AS login_name,
                           child_ns.nspname AS child_schema, child.relname AS child_name,
                           expected_ns.nspname AS expected_schema, expected.relname AS expected_name,
                           actual_ns.nspname AS actual_schema, actual.relname AS actual_name,
                           fk.confdeltype AS delete_rule, count(fk.conrelid) OVER () AS fk_count,
                           CASE
                               WHEN fk.conrelid IS NULL THEN 'NO_FOREIGN_KEY'
                               WHEN fk.confrelid IS DISTINCT FROM expected.oid THEN 'WRONG_PARENT'
                               WHEN pg_catalog.array_length(fk.conkey,1) IS DISTINCT FROM 1
                                 OR pg_catalog.array_length(fk.confkey,1) IS DISTINCT FROM 1 THEN 'COMPOSITE'
                               WHEN child_col.attnum IS NULL THEN 'WRONG_CHILD_COLUMN'
                               WHEN parent_col.attnum IS NULL THEN 'WRONG_PARENT_COLUMN'
                               WHEN fk.confdeltype IS DISTINCT FROM 'c' THEN 'DELETE_RULE'
                               ELSE 'MATCH'
                           END AS reason
                    FROM pg_catalog.pg_class child
                    JOIN pg_catalog.pg_namespace child_ns ON child_ns.oid = child.relnamespace
                    CROSS JOIN pg_catalog.pg_class expected
                    JOIN pg_catalog.pg_namespace expected_ns ON expected_ns.oid = expected.relnamespace
                    LEFT JOIN pg_catalog.pg_constraint fk ON fk.conrelid = child.oid AND fk.contype = 'f'
                    LEFT JOIN pg_catalog.pg_class actual ON actual.oid = fk.confrelid
                    LEFT JOIN pg_catalog.pg_namespace actual_ns ON actual_ns.oid = actual.relnamespace
                    LEFT JOIN pg_catalog.pg_attribute child_col ON child_col.attrelid = fk.conrelid
                        AND child_col.attnum = ANY(fk.conkey) AND child_col.attname = 'run_id' AND NOT child_col.attisdropped
                    LEFT JOIN pg_catalog.pg_attribute parent_col ON parent_col.attrelid = fk.confrelid
                        AND parent_col.attnum = ANY(fk.confkey) AND parent_col.attname = 'run_id' AND NOT parent_col.attisdropped
                    WHERE child.oid = CAST(? AS pg_catalog.regclass) AND expected.oid = CAST(? AS pg_catalog.regclass)
                )
                SELECT * FROM candidates
                ORDER BY (reason = 'MATCH') DESC, (reason = 'WRONG_PARENT'), reason, actual_schema, actual_name, delete_rule
                LIMIT 1
                """;
        try (var statement = connection.prepareStatement(query)) {
            statement.setString(1, childTable);
            statement.setString(2, archiveTable);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new StructureMismatch("ARCHIVE_FOREIGN_KEY", "mode=PG_CATALOG reason=NO_RELATION");
                String reason = rows.getString("reason");
                if ("MATCH".equals(reason)) return;
                String detail = "mode=PG_CATALOG reason=" + reason + " fkCount=" + rows.getLong("fk_count")
                    + " db=" + diagnosticIdentifier(rows.getString("db_name")) + " user=" + diagnosticIdentifier(rows.getString("login_name"))
                    + " child=" + diagnosticRelation(rows, "child") + " expectedParent=" + diagnosticRelation(rows, "expected")
                    + " actualParent=" + diagnosticRelation(rows, "actual") + " deleteRule=" + diagnosticIdentifier(rows.getString("delete_rule"));
                throw new StructureMismatch("ARCHIVE_FOREIGN_KEY", detail);
            }
        }
    }

    private static String diagnosticRelation(ResultSet rows, String role) throws SQLException {
        String table = rows.getString(role + "_name");
        return table == null ? "-" : diagnosticIdentifier(rows.getString(role + "_schema")) + "." + diagnosticIdentifier(table);
    }

    private static String diagnosticIdentifier(String value) {
        if (value == null) return "-";
        return value.matches("[A-Za-z0-9_$-]{1,64}") ? value : "<redacted>";
    }

    private static boolean sameNamespace(String header,String child,String parent) {
        // Some drivers report the catalog only on FK metadata. Catalog/schema names can be case-sensitive.
        String expected=header==null ? blankToNull(child) : header;
        return Objects.equals(expected,blankToNull(parent));
    }
    private record Identity(String catalog,String schema,String table) {}
    private static Identity identity(DatabaseMetaData metadata,ResultSetMetaData columns,String name) throws SQLException {
        String actual=blankToNull(columns.getTableName(1));
        if(actual==null)actual=metadata.storesLowerCaseIdentifiers()?name.toLowerCase(Locale.ROOT):name;
        return new Identity(blankToNull(columns.getCatalogName(1)),blankToNull(columns.getSchemaName(1)),actual);
    }
    private static String blankToNull(String value){return value==null||value.isEmpty()?null:value;}
    /** A fixed validation reason; column names here come exclusively from the expected schema. */
    public static final class StructureMismatch extends SQLException {
        private final String check;
        private final String detail;
        private StructureMismatch(String check) {
            this(check, "");
        }
        private StructureMismatch(String check, String detail) {
            super("Existing full sample table has an incompatible structure","HY000");
            this.check=check;
            this.detail=detail;
        }
        public String check() { return check; }
        /** Bounded operational detail kept out of the exception message and persisted task history. */
        public String detail() { return detail; }
    }

    private static void ensureIndex(Connection connection,String name,long id) throws SQLException {
        String index="TSS_FD_"+id+"_K";
        if(hasIndex(connection,name,index))return;
        try(var statement=connection.createStatement()) {
            statement.execute("CREATE INDEX "+index+" ON "+name+"(RUN_ID,LINE_RESULT,PATTERN_ID,DIFF_NO)");
        } catch(SQLException race) {if(!hasIndex(connection,name,index))throw race;}
    }
    private static boolean hasIndex(Connection connection,String name,String index) throws SQLException {
        try(var statement=connection.prepareStatement("SELECT * FROM "+name+" WHERE 1=0");var rows=statement.executeQuery()) {
            var columns=rows.getMetaData();
            var metadata=connection.getMetaData();
            var table=identity(metadata,columns,name);
            try(var indexes=metadata.getIndexInfo(table.catalog(),table.schema(),table.table(),false,false)) {
                var ordered=new TreeMap<Short,String>();
                while(indexes.next())if(index.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) {
                    String column=indexes.getString("COLUMN_NAME");
                    if(column!=null)ordered.put(indexes.getShort("ORDINAL_POSITION"),column.toUpperCase(Locale.ROOT));
                }
                return new ArrayList<>(ordered.values()).equals(List.of("RUN_ID","LINE_RESULT","PATTERN_ID","DIFF_NO"));
            }
        }
    }
}
