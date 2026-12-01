package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.sql.SparkSession;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TaskDatabaseSnapshotTest {
    private static final ObjectMapper JSON=new ObjectMapper();

    @ParameterizedTest @ValueSource(ints={100,-1})
    void freezesQueryProjectionAndPublishesUnnormalizedKeysInSampleAndFullModes(int limit) throws Exception {
        try(var f=new Fixture(limit)) {
            String originSource="(SELECT t.TEXT_KEY AS \"sku\",t.V AS \"amount\",t.NUM_KEY AS \"seq\" FROM SOURCE_T t "
                + "LEFT JOIN (SELECT 1 AS K) x ON x.K=1 WHERE t.ROW_DATE='${HDRQ}') origin_src";
            String destinationSource="(SELECT NUM_KEY AS \"seq\",TEXT_KEY AS \"SKU\",V AS \"AMOUNT\" FROM TARGET_T WHERE ROW_DATE='${HDRQ}') destination_src";
            try(var sql=f.metadata.createStatement()) {
                sql.execute("DELETE FROM TSS_BCOMP_FIELD_NEW");
                sql.execute("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_MEMO,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG) VALUES(7,'SEQ',' 序号 ','2',8,8,'1','0'),(7,'AMOUNT',NULL,'1',24,24,'0','0'),(7,'SKU','商品','1',66,66,'1','0')");
                sql.execute("""
                    UPDATE TSS_BCOMP_TABLE_SQL_NEW SET RECORD_QUERY_CONFIG='{"origin":{"table":"PUBLIC.SOURCE_T","keys":{"SEQ":"NUM_KEY","SKU":"TEXT_KEY"}}}'
                    """);
            }
            try(var sql=f.origin.createStatement()) {
                sql.execute("CREATE TABLE SOURCE_T(TEXT_KEY VARCHAR(30000),NUM_KEY DECIMAL(18,4),V VARCHAR(32),ROW_DATE VARCHAR(8),HIDDEN_COLUMN VARCHAR(10))");
                sql.execute("INSERT INTO SOURCE_T VALUES(' tenant-A ',7,'old','20261129','hidden'),(' origin-only ',NULL,'value','20261129','hidden'),('offdate',11,'off','20261130','hidden')");
            }
            try(var insert=f.origin.prepareStatement("INSERT INTO SOURCE_T VALUES(?,9,'wide','20261129','hidden')")) {
                insert.setString(1,"wide"+" ".repeat(16*1024));
                insert.executeUpdate();
            }
            try(var sql=f.destination.createStatement()) {
                sql.execute("CREATE TABLE TARGET_T(TEXT_KEY VARCHAR(30000),NUM_KEY VARCHAR(32),V VARCHAR(32),ROW_DATE VARCHAR(8),HIDDEN_COLUMN VARCHAR(10))");
                sql.execute("INSERT INTO TARGET_T VALUES('tenant-A',' 7.0 ','new','20261129','hidden'),(' destination-only ',NULL,'value','20261129','hidden')");
            }
            String[] args=f.arguments();
            args[14]=originSource;args[19]=destinationSource;args[20]="20261129";
            run(args);

            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT QUERY_CONTEXT_JSON FROM TSS_BCOMP_RESULT_NEW WHERE RESULT_DATE='20261129'")) {
                assertTrue(rows.next());
                String persisted=rows.getString(1);
                assertNotNull(persisted,"Publication must save the date-expanded query and physical lookup snapshot");
                var context=JSON.readTree(persisted);
                assertEquals(1,context.path("version").asInt());
                assertEquals(JSON.readTree("""
                    [{"name":"SEQ","label":"序号","key":true,"comparisonType":"2","originPosition":3,"destinationPosition":1},
                     {"name":"AMOUNT","label":"AMOUNT","key":false,"comparisonType":"1","originPosition":2,"destinationPosition":3},
                     {"name":"SKU","label":"商品","key":true,"comparisonType":"1","originPosition":1,"destinationPosition":2}]
                    """),context.path("fields"));
                var origin=context.path("origin");
                var destination=context.path("destination");
                assertFrozenSide(origin,originSource.replace("${HDRQ}","20261129"),f.originUrl);
                assertFrozenSide(destination,destinationSource.replace("${HDRQ}","20261129"),f.destinationUrl);
                assertEquals(JSON.readTree("""
                    [{"label":"sku","jdbcType":12,"typeName":"CHARACTER VARYING"},
                     {"label":"amount","jdbcType":12,"typeName":"CHARACTER VARYING"},
                     {"label":"seq","jdbcType":3,"typeName":"DECIMAL"}]
                    """), origin.path("columns"));
                assertEquals(JSON.readTree("""
                    [{"label":"seq","jdbcType":12,"typeName":"CHARACTER VARYING"},
                     {"label":"SKU","jdbcType":12,"typeName":"CHARACTER VARYING"},
                     {"label":"AMOUNT","jdbcType":12,"typeName":"CHARACTER VARYING"}]
                    """), destination.path("columns"));
                assertEquals(JSON.readTree("""
                    {"table":"PUBLIC.SOURCE_T","keys":{"SEQ":"NUM_KEY","SKU":"TEXT_KEY"}}
                    """),origin.path("lookup"));
                assertFalse(destination.has("lookup"));
                assertFalse(persisted.contains(f.originUrl));
                assertFalse(persisted.contains(f.destinationUrl));
                assertFalse(persisted.contains(Fixture.ORIGIN_PASSWORD));
                assertFalse(persisted.contains(Fixture.DESTINATION_PASSWORD));
                assertFalse(rows.next());
            }

            var samples=new HashMap<String,JsonNode>();
            String detailTable=limit==-1?"TSS_BCOMP_FD_7":"TSS_BCOMP_DTL_NEW";
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT COMP_INDEX_STR,DETAIL_JSON FROM "+detailTable)) {
                while(rows.next())samples.put(rows.getString(1),JSON.readTree(rows.getString(2)));
            }
            assertEquals(Set.of("[\"7\",\"tenant-A\"]","[null,\"origin-only\"]","[null,\"destination-only\"]","[\"9\",\"wide\"]"),samples.keySet());
            JsonNode changed=samples.get("[\"7\",\"tenant-A\"]");
            assertRawKeys(changed,"4", """
                [{"name":"SEQ","label":"序号","value":"7","originRawValue":"7.0000","destinationRawValue":" 7.0 "},
                 {"name":"SKU","label":"商品","value":"tenant-A","originRawValue":" tenant-A ","destinationRawValue":"tenant-A"}]
                """);
            assertTrue(changed.path("queryFieldsAvailable").asBoolean());
            assertEquals(JSON.readTree("[\"AMOUNT\"]"),changed.path("queryFields"));
            assertRawKeys(samples.get("[null,\"origin-only\"]"),"3", """
                [{"name":"SEQ","label":"序号","value":null,"originRawValue":null,"destinationRawValue":null},
                 {"name":"SKU","label":"商品","value":"origin-only","originRawValue":" origin-only ","destinationRawValue":null}]
                """);
            assertRawKeys(samples.get("[null,\"destination-only\"]"),"2", """
                [{"name":"SEQ","label":"序号","value":null,"originRawValue":null,"destinationRawValue":null},
                 {"name":"SKU","label":"商品","value":"destination-only","originRawValue":null,"destinationRawValue":" destination-only "}]
                """);
            var wide=samples.get("[\"9\",\"wide\"]");
            assertEquals("3",wide.path("type").asText());
            assertEquals(JSON.readTree("false"),wide.path("rawKeysAvailable"));
            assertEquals(JSON.readTree("""
                [{"name":"SEQ","label":"序号","value":"9","originRawValue":null,"destinationRawValue":null},
                 {"name":"SKU","label":"商品","value":"wide","originRawValue":null,"destinationRawValue":null}]
                """),wide.path("keys"));
            if(limit==-1) {
                try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("""
                    SELECT r.ORIGIN_ROW_JSON,r.DESTINATION_ROW_JSON,a.RECORD_STORAGE_VERSION
                    FROM TSS_BCOMP_FD_7 r JOIN TSS_BCOMP_FULL_ARCHIVE_NEW a ON a.RUN_ID=r.RUN_ID
                    WHERE r.COMP_INDEX_STR='["7","tenant-A"]'
                    """)) {
                    assertTrue(rows.next());
                    assertEquals(JSON.readTree("[\"7.0000\",\"old\",\" tenant-A \"]"),JSON.readTree(rows.getString(1)));
                    assertEquals(JSON.readTree("[\" 7.0 \",\"new\",\"tenant-A\"]"),JSON.readTree(rows.getString(2)));
                    assertEquals(1,rows.getInt(3));
                }
            }
        }
    }

    @Test void fullArchiveKeepsUntrimmedLongIgnoredEqualAndNullValuesInFieldOrder() throws Exception {
        String longOrigin=" "+"长".repeat(2500)+"\n\"origin\" ";
        String longDestination=" "+"长".repeat(2500)+"\n\"destination\" ";
        try(var f=new Fixture(-1)) {
            try(var sql=f.metadata.createStatement()) {
                sql.execute("""
                    INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG)
                    VALUES (7,'IGNORED','1',3,3,'0','1'), (7,'SAME','1',4,4,'0','0'), (7,'NULLABLE','1',5,5,'0','0')
                    """);
            }
            for(var source:List.of(f.origin,f.destination)) {
                try(var sql=source.createStatement()) {
                    sql.execute("ALTER TABLE A ALTER COLUMN AMOUNT VARCHAR(30000)");
                    sql.execute("ALTER TABLE A ADD IGNORED VARCHAR(20)");
                    sql.execute("ALTER TABLE A ADD SAME VARCHAR(20)");
                    sql.execute("ALTER TABLE A ADD NULLABLE VARCHAR(20)");
                }
                try(var update=source.prepareStatement("UPDATE A SET AMOUNT=?,IGNORED=?,SAME=? WHERE ID='2'")) {
                    boolean origin=source==f.origin;
                    update.setString(1,origin?longOrigin:longDestination);
                    update.setString(2,origin?"ignore original":"ignore changed");
                    update.setString(3,origin?" same ":"same");
                    update.executeUpdate();
                }
            }
            run(f.arguments());
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("""
                SELECT a.QUERY_CONTEXT_JSON,r.ORIGIN_ROW_JSON,r.DESTINATION_ROW_JSON,r.FIELDS_JSON,r.DETAIL_JSON
                FROM TSS_BCOMP_FULL_ARCHIVE_NEW a JOIN TSS_BCOMP_FD_7 r ON a.RUN_ID=r.RUN_ID
                WHERE r.LINE_RESULT='4'
                """)) {
                assertTrue(rows.next());
                var fields=JSON.readTree(rows.getString(1)).path("fields");
                var names=new ArrayList<String>();
                fields.forEach(field->names.add(field.path("name").asText()));
                assertEquals(List.of("ID","AMOUNT","IGNORED","SAME","NULLABLE"),names);
                var origin=JSON.readTree(rows.getString(2));
                var destination=JSON.readTree(rows.getString(3));
                assertEquals(JSON.createArrayNode().add("2").add(longOrigin).add("ignore original").add(" same ").addNull(),origin);
                assertEquals(JSON.createArrayNode().add("2").add(longDestination).add("ignore changed").add("same").addNull(),destination);
                assertEquals(JSON.readTree("[\"AMOUNT\"]"),JSON.readTree(rows.getString(4)));
                var detail=JSON.readTree(rows.getString(5));
                assertTrue(detail.path("truncated").asBoolean());
                assertEquals(1024,detail.path("fields").get(0).path("originValue").asText().length());
                assertFalse(rows.next());
            }
        }
    }

    private static void assertFrozenSide(JsonNode side,String source,String url) throws Exception {
        assertEquals(source,side.path("source").asText());
        assertEquals("SELECT * FROM "+source,side.path("sql").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(("org.h2.Driver\n"+url+"\nsa").getBytes(StandardCharsets.UTF_8))),side.path("endpointFingerprint").asText());
    }

    private static void assertRawKeys(JsonNode sample,String type,String expected) throws Exception {
        assertEquals(type,sample.path("type").asText());
        assertTrue(sample.path("rawKeysAvailable").asBoolean());
        assertEquals(JSON.readTree(expected),sample.path("keys"));
    }
    @ParameterizedTest @ValueSource(ints={100,-1})
    void readsChosenDatabasesAndPublishesTheirTaskSnapshotInSampleAndFullModes(int limit) throws Exception {
        try(var f=new Fixture(limit)) {
            try(var sql=f.metadata.createStatement()) {
                sql.execute("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_ID=3,ORIGIN_DATABASE_NAME='SIT',DESTINATION_DATABASE_ID=4,DESTINATION_DATABASE_NAME='UAT' WHERE TASK_BATCH='chosen'");
                sql.execute("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID) VALUES(7,'20261130','decoy','D','2',1,2)");
                sql.execute("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_NAME='renamed-after-submission' WHERE DATABASE_ID=3");
            }
            run(f.arguments());
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,DIFFERENT_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DETAIL_LIMIT FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=7")) {
                assertTrue(rows.next());
                assertEquals(3,rows.getLong(1));assertEquals("SIT",rows.getString(2));
                assertEquals(4,rows.getLong(3));assertEquals("UAT",rows.getString(4));
                assertEquals(3,rows.getLong(5));assertEquals(3,rows.getLong(6));
                assertEquals(1,rows.getLong(7));assertEquals(1,rows.getLong(8));
                assertEquals(1,rows.getLong(9));assertEquals(1,rows.getLong(10));
                assertEquals(limit,rows.getInt(11));assertFalse(rows.next());
            }
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT TASK_BATCH,TASK_STATE FROM TSS_BCOMP_TASK_NEW ORDER BY TASK_BATCH")) {
                assertTrue(rows.next());assertEquals("chosen",rows.getString(1));assertEquals("3",rows.getString(2));
                assertTrue(rows.next());assertEquals("decoy",rows.getString(1));assertEquals("2",rows.getString(2));
            }
        }
    }

    @Test void incompleteTaskSnapshotFailsBeforePublishingAnyResult() throws Exception {
        try(var f=new Fixture(100);var sql=f.metadata.createStatement()) {
            sql.execute("UPDATE TSS_BCOMP_TASK_NEW SET ORIGIN_DATABASE_ID=3 WHERE TASK_BATCH='chosen'");
            assertThrows(Exception.class,()->run(f.arguments()));
            try(var rows=sql.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW")) {rows.next();assertEquals(0,rows.getLong(1));}
            try(var rows=sql.executeQuery("SELECT TASK_STATE,FTASK_REASON FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH='chosen'")) {
                rows.next();assertEquals("4",rows.getString(1));
                assertTrue(rows.getString(2).contains("TASK_DATABASE_CONTEXT_INVALID"),"Incomplete connection identity needs a stable, credential-free diagnostic");
            }
        }
    }

    @Test void incompatibleFullTableFailsBeforeOpeningEitherSource() throws Exception {
        try(var f=new Fixture(-1);var sql=f.metadata.createStatement()) {
            sql.execute("CREATE TABLE TSS_BCOMP_FD_7(RUN_ID VARCHAR(36))");
            String[] args=f.arguments();
            args[13]="missing.test.SourceDriver";
            assertThrows(SQLException.class,()->run(args));
            try(var rows=sql.executeQuery("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH='chosen'")) {
                assertTrue(rows.next());assertEquals("4",rows.getString(1));
            }
            try(var rows=sql.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW")) {
                assertTrue(rows.next());assertEquals(0,rows.getLong(1));
            }
        }
    }

    @Test void legacyTaskWithBothIdsNullKeepsConfigurationFallback() throws Exception {
        try(var f=new Fixture(0)) {
            run(f.arguments());
            try(var sql=f.metadata.createStatement();var rows=sql.executeQuery("SELECT ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID FROM TSS_BCOMP_RESULT_NEW")) {
                assertTrue(rows.next());assertEquals(1,rows.getLong(1));assertEquals(2,rows.getLong(2));
            }
        }
    }

    private static void run(String[] args) throws Exception {
        var previous=new HashMap<String,String>();
        Map.of("spark.master","local[2]","spark.ui.enabled","false","spark.driver.host","127.0.0.1",
            "spark.driver.bindAddress","127.0.0.1","spark.default.parallelism","2","spark.sql.shuffle.partitions","2")
            .forEach((key,value)->{previous.put(key,System.getProperty(key));System.setProperty(key,value);});
        try {SparkHandlerTable.main(args);}
        finally {
            if(SparkSession.getDefaultSession().isDefined())SparkSession.getDefaultSession().get().stop();
            SparkSession.clearActiveSession();SparkSession.clearDefaultSession();
            previous.forEach((key,value)->{if(value==null)System.clearProperty(key);else System.setProperty(key,value);});
        }
    }

    private static class Fixture implements AutoCloseable {
        static final String ORIGIN_PASSWORD="synthetic-origin-password";
        static final String DESTINATION_PASSWORD="synthetic-destination-password";
        final String metadataUrl="jdbc:h2:mem:task_meta_"+UUID.randomUUID();
        final String originUrl="jdbc:h2:mem:task_origin_"+UUID.randomUUID();
        final String destinationUrl="jdbc:h2:mem:task_dest_"+UUID.randomUUID();
        final Connection metadata=DriverManager.getConnection(metadataUrl,"sa","");
        final Connection origin=DriverManager.getConnection(originUrl,"sa",ORIGIN_PASSWORD);
        final Connection destination=DriverManager.getConnection(destinationUrl,"sa",DESTINATION_PASSWORD);
        Fixture(int limit) throws Exception {
            try(var reader=Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) {RunScript.execute(metadata,reader);}
            try(var sql=metadata.createStatement()) {
                sql.execute("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(1,'default-origin'),(2,'default-destination'),(3,'SIT'),(4,'UAT')");
                sql.execute("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_MODULE,BCOMP_SAMPLE_LIMIT) VALUES(7,'amounts','dept',"+limit+")");
                sql.execute("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID) VALUES(7,1,2)");
                sql.execute("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG) VALUES(7,'ID','1',1,1,'1','0'),(7,'AMOUNT','1',2,2,'0','0')");
                sql.execute("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) VALUES(7,'20261130','chosen','D','2')");
            }
            try(var sql=origin.createStatement()) {sql.execute("CREATE TABLE A(ID VARCHAR(10),AMOUNT VARCHAR(20))");sql.execute("INSERT INTO A VALUES('1','100'),('2','200'),('3','300')");}
            try(var sql=destination.createStatement()) {sql.execute("CREATE TABLE A(ID VARCHAR(10),AMOUNT VARCHAR(20))");sql.execute("INSERT INTO A VALUES('1','100'),('2','201'),('4','400')");}
        }
        String[] arguments() {return new String[]{"task-selection",metadataUrl,"sa","","org.h2.Driver","100","7","20261130","chosen","D",originUrl,"sa",ORIGIN_PASSWORD,"org.h2.Driver","A",destinationUrl,"sa",DESTINATION_PASSWORD,"org.h2.Driver","A","20261130"};}
        @Override public void close() throws SQLException {destination.close();origin.close();metadata.close();}
    }
}
