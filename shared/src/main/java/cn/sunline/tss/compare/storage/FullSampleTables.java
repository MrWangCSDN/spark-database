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

    /** Read-only inspection: false means absent; an incompatible existing table is an error. */
    public static boolean ready(Connection connection,long configurationId) throws SQLException {
        return structureReady(connection,configurationId) && hasIndex(connection,tableName(configurationId),"TSS_FD_"+configurationId+"_K");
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
                SELECT 1
                FROM pg_catalog.pg_constraint fk
                JOIN pg_catalog.pg_attribute child_col
                  ON child_col.attrelid = fk.conrelid AND child_col.attnum = ANY(fk.conkey)
                JOIN pg_catalog.pg_attribute parent_col
                  ON parent_col.attrelid = fk.confrelid AND parent_col.attnum = ANY(fk.confkey)
                WHERE fk.conrelid = CAST(? AS pg_catalog.regclass)
                  AND fk.confrelid = CAST(? AS pg_catalog.regclass)
                  AND fk.contype = 'f' AND fk.confdeltype = 'c'
                  AND pg_catalog.array_length(fk.conkey, 1) = 1 AND pg_catalog.array_length(fk.confkey, 1) = 1
                  AND child_col.attname = 'run_id' AND parent_col.attname = 'run_id'
                  AND NOT child_col.attisdropped AND NOT parent_col.attisdropped
                """;
        try (var statement = connection.prepareStatement(query)) {
            statement.setString(1, childTable);
            statement.setString(2, archiveTable);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new StructureMismatch("ARCHIVE_FOREIGN_KEY");
            }
        }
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
        private StructureMismatch(String check) {
            super("Existing full sample table has an incompatible structure","HY000");
            this.check=check;
        }
        public String check() { return check; }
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
