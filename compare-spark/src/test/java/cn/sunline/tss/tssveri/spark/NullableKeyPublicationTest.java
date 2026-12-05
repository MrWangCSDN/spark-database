package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.sql.SparkSession;
import org.h2.tools.RunScript;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NullableKeyPublicationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Integer> DIFFERENCE_KEYS = Map.of(
        "3 [\"duplicate\",null]", 2,
        "3 [\"mismatch\",null]", 1,
        "3 [null,\"origin-extra\"]", 1,
        "2 [\"mismatch\",\"present\"]", 1,
        "2 [null,\"destination-extra\"]", 1,
        "4 [\"changed\",null]", 1
    );

    @ParameterizedTest(name = "sample limit {0}")
    @CsvSource({"0, 0, 0, 0", "2, 2, 2, 1", "-1, 4, 2, 1"})
    void publishesUniqueNullableComparisonsAndDuplicateSurpluses(
            int limit, int originSaved, int destinationSaved, int differentSaved) throws Exception {
        String url = "jdbc:h2:mem:nullable_publication_" + UUID.randomUUID();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            setup(connection, sql, limit);
            runComparison(url);

            String runId;
            try (var result = sql.executeQuery("SELECT * FROM TSS_BCOMP_RESULT_NEW")) {
                assertTrue(result.next());
                assertSummary(result, limit, originSaved, destinationSaved, differentSaved);
                runId = result.getString("RUN_ID");
                assertFalse(result.next());
            }
            try (var task = sql.executeQuery("SELECT * FROM TSS_BCOMP_TASK_NEW")) {
                assertTrue(task.next());
                assertEquals("3", task.getString("TASK_STATE"));
                assertEquals("1", task.getString("TASK_RESULT"));
                assertEquals(10, task.getLong("FILE1_ACOUNT"));
                assertEquals(8, task.getLong("FILE2_ACOUNT"));
                assertFalse(task.next());
            }
            assertFieldCounts(sql, runId, differentSaved);

            try (var archive = sql.executeQuery("SELECT * FROM TSS_BCOMP_FULL_ARCHIVE_NEW")) {
                if (limit == -1) {
                    assertTrue(archive.next());
                    assertEquals(runId, archive.getString("RUN_ID"));
                    assertEquals(1, archive.getInt("RECORD_STORAGE_VERSION"));
                    assertSummary(archive, limit, originSaved, destinationSaved, differentSaved);
                }
                assertFalse(archive.next());
            }
            assertDetails(sql, limit == -1, originSaved, destinationSaved, differentSaved);
        }
    }

    @ParameterizedTest(name = "duplicate samples {0}")
    @CsvSource({"0,0", "2,2", "-1,7"})
    void publishesCompleteKeyJoinFanoutWithoutLosingPhysicalRows(int limit,int saved) throws Exception {
        String url="jdbc:h2:mem:complete_key_"+UUID.randomUUID();
        try(var connection=DriverManager.getConnection(url,"sa","");var sql=connection.createStatement()) {
            setup(connection,sql,limit);
            sql.execute("DELETE FROM NULLABLE_ORIGIN");
            sql.execute("DELETE FROM NULLABLE_DESTINATION");
            sql.execute("INSERT INTO NULLABLE_ORIGIN(TENANT_ID,ITEM_ID,AMOUNT) VALUES('A','I','10'),('B','I','20')");
            sql.execute("INSERT INTO NULLABLE_DESTINATION(TENANT_ID,ITEM_ID,AMOUNT) VALUES('A','I','10')");
            String origin="""
                (SELECT d.TENANT_ID,d.ITEM_ID,CASE WHEN n=1 THEN d.AMOUNT ELSE '11' END AS AMOUNT,
                    d.BOOK_DATE,d.STATUS_CODE,d.NULLABLE_CODE,d.LABEL_TEXT,d.IGNORED_NOTE,d.WAIVED_VALUE
                 FROM NULLABLE_ORIGIN d CROSS JOIN (VALUES(1),(2)) copies(n)) origin_rows
                """.strip();
            String destination="(SELECT d.* FROM NULLABLE_DESTINATION d CROSS JOIN (VALUES(1),(2),(3)) copies(n)) dest_rows";
            runComparison(url,origin,destination);
            String[] headers=limit==-1 ? new String[]{"TSS_BCOMP_RESULT_NEW","TSS_BCOMP_FULL_ARCHIVE_NEW"}
                : new String[]{"TSS_BCOMP_RESULT_NEW"};
            for(String table:headers) try(var header=sql.executeQuery("SELECT * FROM "+table)) {
                assertTrue(header.next());
                assertEquals(4,header.getLong("ORIGIN_COUNT"));
                assertEquals(3,header.getLong("DESTINATION_COUNT"));
                assertEquals(4,header.getLong("DUPLICATE_ORIGIN_COUNT"));
                assertEquals(3,header.getLong("DUPLICATE_DESTINATION_COUNT"));
                assertEquals(saved,header.getLong("DUPLICATE_SAMPLES"));
                for(String column:List.of("MATCHED_COUNT","ONLY_ORIGIN_COUNT","ONLY_DESTINATION_COUNT","DIFFERENT_COUNT","FIELD_COUNTS_SIZE"))
                    assertEquals(0,header.getLong(column),column);
                assertFalse(header.next());
            }
            try(var task=sql.executeQuery("SELECT TASK_STATE,TASK_RESULT,FILE1_FCOUNT,FILE2_FCOUNT FROM TSS_BCOMP_TASK_NEW")) {
                assertTrue(task.next());
                assertEquals("3",task.getString(1));
                assertEquals("1",task.getString(2));
                assertEquals(0,task.getLong(3));
                assertEquals(0,task.getLong(4));
            }
            var seen=new HashMap<String,Integer>();
            String table=limit==-1?"TSS_BCOMP_FD_1":"TSS_BCOMP_DTL_NEW";
            try(var details=sql.executeQuery("SELECT * FROM "+table)) {
                while(details.next()) {
                    assertEquals("5",details.getString("LINE_RESULT"));
                    var sample=JSON.readTree(details.getString("DETAIL_JSON"));
                    var side=sample.path("duplicateSide").asText();
                    boolean left="origin".equals(side);
                    assertTrue(left || "destination".equals(side));
                    assertEquals(left?"DUP_ORIGIN":"DUP_DESTINATION",details.getString("PATTERN_ID"));
                    var key=sample.path("keys").get(0).path("value").asText();
                    assertEquals("[\""+key+"\",\"I\"]",details.getString("COMP_INDEX_STR"));
                    assertEquals(2,sample.path("duplicateOriginCount").asLong());
                    assertEquals("A".equals(key)?3:0,sample.path("duplicateDestinationCount").asLong());
                    var fields=sample.path("fields");
                    assertEquals(9,fields.size());
                    for(var field:fields) assertTrue(field.path(left?"destinationValue":"originValue").isNull());
                    String amount=fields.get(2).path(left?"originValue":"destinationValue").asText();
                    seen.merge(key+" "+side+" "+amount,1,Integer::sum);
                    if(limit==-1) {
                        assertEquals("[]",details.getString("FIELDS_JSON"));
                        assertNull(details.getString(left?"DESTINATION_ROW_JSON":"ORIGIN_ROW_JSON"));
                        var raw=JSON.readTree(details.getString(left?"ORIGIN_ROW_JSON":"DESTINATION_ROW_JSON"));
                        assertEquals(9,raw.size());
                        assertEquals(amount,raw.get(2).asText());
                    }
                }
            }
            assertEquals(saved,seen.values().stream().mapToInt(Integer::intValue).sum());
            if(limit==-1) assertEquals(Map.of("A origin 10",1,"A origin 11",1,"A destination 10",3,
                "B origin 20",1,"B origin 11",1),seen);
            if(limit==2) {
                assertEquals(1,seen.get("A destination 10"));
                assertTrue(seen.containsKey("A origin 10") || seen.containsKey("A origin 11"));
            }
        }
    }

    private static void setup(Connection connection, Statement sql, int limit) throws Exception {
        try (var schema = Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) {
            RunScript.execute(connection, schema);
        }
        try (var config = connection.prepareStatement("""
                INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_SAMPLE_LIMIT)
                VALUES(1,'nullable publication',?)
                """)) {
            config.setInt(1, limit);
            config.executeUpdate();
        }
        sql.execute("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(1,'origin'),(2,'destination')");
        sql.execute("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID) VALUES(1,1,2)");
        sql.execute("""
            INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,
                FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG,FIELD_ENUM_INDEX,FIELD_IGNORE_VALUE)
            VALUES (1,'TENANT_ID','1',1,2,'1','0',NULL,NULL),
                   (1,'ITEM_ID','1',2,1,'1','0',NULL,NULL),
                   (1,'AMOUNT','2',3,3,'0','0',NULL,NULL),
                   (1,'BOOK_DATE','4',4,4,'0','0',NULL,NULL),
                   (1,'STATUS_CODE','3',5,5,'0','0',7,NULL),
                   (1,'NULLABLE_CODE','3',6,6,'0','0',7,NULL),
                   (1,'LABEL_TEXT','1',7,7,'0','0',NULL,NULL),
                   (1,'IGNORED_NOTE','1',8,8,'0','1',NULL,NULL),
                   (1,'WAIVED_VALUE','1',9,9,'0','0',NULL,'8')
            """);
        sql.execute("INSERT INTO TSS_BCOMP_ENUM_NEW VALUES(7,'OLD','NEW'),(7,'SAME','SAME')");
        sql.execute("INSERT INTO TSS_IGNORE_VALUE_NEW VALUES(8,'WAIVE')");
        sql.execute("""
            INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE)
            VALUES(1,'20261117','1','A','2')
            """);
        for (String table : new String[]{"NULLABLE_ORIGIN", "NULLABLE_DESTINATION"}) {
            sql.execute("CREATE TABLE " + table + """
                (TENANT_ID VARCHAR(30), ITEM_ID VARCHAR(30), AMOUNT VARCHAR(30),
                 BOOK_DATE VARCHAR(30) DEFAULT '2026-11-17', STATUS_CODE VARCHAR(30) DEFAULT 'SAME',
                 NULLABLE_CODE VARCHAR(30), LABEL_TEXT VARCHAR(30) DEFAULT 'label',
                 IGNORED_NOTE VARCHAR(30) DEFAULT 'note', WAIVED_VALUE VARCHAR(30) DEFAULT 'value',
                 UNIQUE(TENANT_ID, ITEM_ID))
                """);
        }
        sql.execute("""
            INSERT INTO NULLABLE_ORIGIN(TENANT_ID, ITEM_ID, AMOUNT) VALUES
                ('duplicate',NULL,'7'),('duplicate',NULL,'7'),('duplicate',NULL,'7'),
                ('duplicate',NULL,'7'),('duplicate',NULL,'7'),
                (' changed ',NULL,'100'),('same',NULL,'9'),('mismatch',NULL,'3'),(NULL,'origin-extra','5')
            """);
        sql.execute("""
            INSERT INTO NULLABLE_DESTINATION(TENANT_ID, ITEM_ID, AMOUNT) VALUES
                ('duplicate',NULL,'7'),('duplicate',NULL,'7'),('duplicate',NULL,'7'),
                ('changed',NULL,'101'),('same',NULL,'9'),('mismatch','present','3'),(NULL,'destination-extra','5')
            """);
        sql.execute("""
            INSERT INTO NULLABLE_ORIGIN VALUES('semantic',NULL,'1.00','2026-11-17','OLD',NULL,' label ','discard','WAIVE')
            """);
        sql.execute("""
            INSERT INTO NULLABLE_DESTINATION VALUES('semantic',NULL,'1','2026/11/17','NEW',NULL,'label','other','other')
            """);
    }

    private static void runComparison(String url) throws Exception {
        runComparison(url,"NULLABLE_ORIGIN","""
            (SELECT ITEM_ID,TENANT_ID,AMOUNT,BOOK_DATE,STATUS_CODE,NULLABLE_CODE,LABEL_TEXT,IGNORED_NOTE,WAIVED_VALUE
             FROM NULLABLE_DESTINATION) destination_projection
            """.strip());
    }

    private static void runComparison(String url,String origin,String destination) throws Exception {
        var properties = Map.of(
            "spark.master", "local[2]", "spark.ui.enabled", "false",
            "spark.driver.host", "127.0.0.1", "spark.driver.bindAddress", "127.0.0.1",
            "spark.default.parallelism", "2", "spark.sql.shuffle.partitions", "2",
            "spark.compare.fieldMatchByName", "true");
        var previous = new HashMap<String, String>();
        properties.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try {
            SparkHandlerTable.main(new String[]{
                "nullable-publication", url, "sa", "", "org.h2.Driver", "2", "1", "20261117", "1", "A",
                url, "sa", "", "org.h2.Driver", origin,
                url, "sa", "", "org.h2.Driver", destination, "20261117"
            });
        } finally {
            SparkSession.clearActiveSession();
            SparkSession.clearDefaultSession();
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private static void assertSummary(ResultSet row, int limit, int originSaved, int destinationSaved, int differentSaved)
            throws Exception {
        long origin = row.getLong("ORIGIN_COUNT");
        long destination = row.getLong("DESTINATION_COUNT");
        long matched = row.getLong("MATCHED_COUNT");
        long onlyOrigin = row.getLong("ONLY_ORIGIN_COUNT");
        long onlyDestination = row.getLong("ONLY_DESTINATION_COUNT");
        long different = row.getLong("DIFFERENT_COUNT");
        assertAll(
            () -> assertEquals(10, origin, "source rows"),
            () -> assertEquals(8, destination, "destination rows"),
            () -> assertEquals(5, matched, "matched rows"),
            () -> assertEquals(4, onlyOrigin, "origin-only rows"),
            () -> assertEquals(2, onlyDestination, "destination-only rows"),
            () -> assertEquals(1, different, "field-different rows"),
            () -> assertEquals(origin, matched + onlyOrigin + different),
            () -> assertEquals(destination, matched + onlyDestination + different)
        );
        assertEquals(limit, row.getInt("DETAIL_LIMIT"));
        assertEquals(originSaved, row.getInt("ORIGIN_SAMPLES"));
        assertEquals(destinationSaved, row.getInt("DESTINATION_SAMPLES"));
        assertEquals(differentSaved, row.getInt("DIFFERENT_SAMPLES"));
        assertEquals(1, row.getInt("FIELD_COUNTS_SIZE"));
        assertEquals(limit == -1 ? 1 : 0, row.getInt("FULL_ARCHIVE_VERSION"));
    }

    private static void assertFieldCounts(Statement sql, String runId, int differentSaved) throws Exception {
        try (var counts = sql.executeQuery("SELECT RUN_ID,FIELD_NAME,DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_COUNT_NEW")) {
            assertTrue(counts.next());
            assertEquals(runId, counts.getString("RUN_ID"));
            assertEquals("AMOUNT", counts.getString("FIELD_NAME"));
            assertEquals(1, counts.getLong("DIFFERENT_COUNT"));
            assertFalse(counts.next());
        }
        try (var patterns = sql.executeQuery("SELECT RUN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW")) {
            assertTrue(patterns.next());
            assertEquals(runId, patterns.getString("RUN_ID"));
            assertEquals(JSON.readTree("[\"AMOUNT\"]"), JSON.readTree(patterns.getString("FIELDS_JSON")));
            assertEquals(1, patterns.getLong("DIFFERENT_COUNT"));
            assertEquals(differentSaved, patterns.getLong("SAMPLE_COUNT"));
            assertFalse(patterns.next());
        }
    }

    private static void assertDetails(Statement sql, boolean full, int originSaved, int destinationSaved, int differentSaved)
            throws Exception {
        if (full) {
            try (var samples = sql.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW")) {
                assertTrue(samples.next());
                assertEquals(0, samples.getLong(1));
            }
        }
        String detailQuery = full
            ? "SELECT * FROM TSS_BCOMP_FD_1"
            : "SELECT LINE_RESULT,COMP_INDEX_STR,DETAIL_JSON FROM TSS_BCOMP_DTL_NEW";
        var kinds = new HashMap<String, Integer>();
        var keys = new HashMap<String, Integer>();
        try (var detail = sql.executeQuery(detailQuery)) {
            while (detail.next()) {
                String kind = detail.getString("LINE_RESULT");
                String key = detail.getString("COMP_INDEX_STR");
                kinds.merge(kind, 1, Integer::sum);
                String identity = kind + " " + key;
                assertTrue(keys.merge(identity, 1, Integer::sum) <= DIFFERENCE_KEYS.getOrDefault(identity, 0), identity);

                JsonNode sample = JSON.readTree(detail.getString("DETAIL_JSON"));
                assertEquals(key, sample.path("key").asText());
                assertTrue(sample.path("rawKeysAvailable").asBoolean());
                JsonNode canonical = JSON.readTree(key);
                JsonNode sampleKeys = sample.path("keys");
                assertEquals(2, sampleKeys.size());
                assertEquals("TENANT_ID", sampleKeys.get(0).path("name").asText());
                assertEquals("ITEM_ID", sampleKeys.get(1).path("name").asText());

                var originKey = JSON.createArrayNode();
                var destinationKey = JSON.createArrayNode();
                for (int i = 0; i < 2; i++) {
                    assertEquals(canonical.get(i), sampleKeys.get(i).path("value"));
                    JsonNode originRaw = sampleKeys.get(i).path("originRawValue");
                    JsonNode destinationRaw = sampleKeys.get(i).path("destinationRawValue");
                    JsonNode expectedOrigin = "2".equals(kind) ? JSON.nullNode() : canonical.get(i);
                    if ("4".equals(kind) && i == 0) expectedOrigin = JSON.getNodeFactory().textNode(" changed ");
                    assertEquals(expectedOrigin, originRaw);
                    assertEquals("3".equals(kind) ? JSON.nullNode() : canonical.get(i), destinationRaw);
                    originKey.add(originRaw);
                    destinationKey.add(destinationRaw);
                }
                if ("4".equals(kind)) {
                    assertEquals(1, sample.path("fields").size());
                    JsonNode amount = sample.path("fields").get(0);
                    assertEquals("AMOUNT", amount.path("name").asText());
                    assertEquals("100", amount.path("originValue").asText());
                    assertEquals("101", amount.path("destinationValue").asText());
                }
                if (full) {
                    assertFullRow(detail.getString("ORIGIN_ROW_JSON"), "2".equals(kind), originKey);
                    assertFullRow(detail.getString("DESTINATION_ROW_JSON"), "3".equals(kind), destinationKey);
                    assertEquals(JSON.readTree("4".equals(kind) ? "[\"AMOUNT\"]" : "[]"),
                        JSON.readTree(detail.getString("FIELDS_JSON")));
                }
            }
        }
        assertEquals(originSaved, kinds.getOrDefault("3", 0));
        assertEquals(destinationSaved, kinds.getOrDefault("2", 0));
        assertEquals(differentSaved, kinds.getOrDefault("4", 0));
        if (full) assertEquals(DIFFERENCE_KEYS, keys);
    }

    private static void assertFullRow(String raw, boolean missingSide, JsonNode rawKey) throws Exception {
        if (missingSide) {
            assertNull(raw);
            return;
        }
        JsonNode row = JSON.readTree(raw);
        assertEquals(9, row.size());
        assertEquals(rawKey.get(0), row.get(0));
        assertEquals(rawKey.get(1), row.get(1));
        assertTrue(row.get(5).isNull());
    }
}
