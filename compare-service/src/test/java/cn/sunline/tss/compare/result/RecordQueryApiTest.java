package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.HexFormat;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;

class RecordQueryApiTest {
    private static final String RESULT = "/api/results/1/20261130";
    private static final String DRIVER = "org.h2.Driver";
    private static final String ORIGIN = "(SELECT x.code AS business_code,x.seq,x.amount FROM records x WHERE x.active=1) src";
    private static final String DESTINATION = "(SELECT code AS business_code,seq,amount FROM records WHERE active=1) src";

    @TempDir Path dir;
    private JdbcTemplate metadata;
    private ObjectNode snapshot;
    private final ObjectMapper json = new ObjectMapper();
    private DailyResultRepository repository;
    private MockMvc mvc;
    private RecordQueryService service;
    private MutableClock clock;

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        metadata = new JdbcTemplate(source);
        clock=new MutableClock(Instant.parse("2026-12-01T04:00:00Z"));
        repository = new DailyResultRepository(source,json,cn.sunline.tss.compare.metadata.MetadataSqlDialect.forType(cn.sunline.tss.compare.metadata.MetadataDbType.GAUSSDB),clock);
        startService(Duration.ofSeconds(10));
        String originUrl = external("origin"," old ", "11");
        String destinationUrl = external("dest","old", "22");
        for (int id : new int[]{10,20}) {
            metadata.update("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION) VALUES(?,?,?,?,?,?,'0')",
                id, "current " + id,id==10?originUrl:destinationUrl,"sa","rotated",DRIVER);
        }
        snapshot = (ObjectNode)json.readTree("""
            {"version":1,"fields":[
              {"name":"CODE","label":"账号","key":true,"comparisonType":"1","originPosition":1,"destinationPosition":1},
              {"name":"SEQ","label":"流水","key":true,"comparisonType":"2","originPosition":2,"destinationPosition":2},
              {"name":"AMOUNT","label":"金额","key":false,"comparisonType":"2","originPosition":3,"destinationPosition":3}
            ]}
            """);
        side("origin",ORIGIN,originUrl);
        side("destination",DESTINATION,destinationUrl);
        metadata.update("""
            INSERT INTO TSS_BCOMP_RESULT_NEW
            (BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,
             DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,
             ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,
             DIFFERENT_SAMPLES,PUBLISHED_AT,QUERY_CONTEXT_JSON)
            VALUES(1,'20261130','v1','20261130','b','N',10,'published origin',20,'published dest',2,2,0,1,1,1,50,1,1,1,'20261130125200',?)
            """, snapshot.toString());
        for (int type=2;type<=4;type++) {
            metadata.update("""
                INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,RESULT_DATE,SAMPLE_NO,COMP_INDEX_STR,LINE_RESULT,DETAIL_JSON)
                VALUES(1,'20261130',?,'["old","1.23"]',?,?)
                """, type+10,String.valueOf(type), detail(" old ","old","001.230","1.230"));
        }
    }

    @AfterEach void stopWorkers() {
        if (service != null) service.close();
        PausedH2Driver.gate=null;
        TransportH2Driver.probe=null;
    }

    private void startService(Duration queryTimeout) {
        if (service!=null) service.close();
        service=new RecordQueryService(repository,new ReadOnlyRecordQuery(),queryTimeout,Duration.ofSeconds(15));
        mvc=MockMvcBuilders.standaloneSetup(new DailyResultController(repository),new RecordQueryController(service,json),
            new FullArchiveController(repository.archives(),service,json))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private void publishArchive() {
        String columns="BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,QUERY_CONTEXT_JSON";
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAIL_LIMIT=-1,PUBLISHED_AT=?",java.time.LocalDateTime.now(clock).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
        metadata.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW("+columns+") SELECT "+columns+" FROM TSS_BCOMP_RESULT_NEW");
        for(int type=2;type<=4;type++)metadata.update("INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON) VALUES('v1',?,?,?, ?,?,'[\"AMOUNT\"]','{}')",
            type+10,String.valueOf(type),"business-key",type==2?null:"[\" old \",\"001.230\",\"11\"]",type==3?null:"[\"old\",\"1.230\",\"22\"]");
    }

    @Test void archiveQueriesFrozenRunAfterDailyReplacementUsingCompleteSavedValues() throws Exception {
        publishArchive();metadata.update("DELETE FROM TSS_BCOMP_DTL_NEW");
        try(var connection=metadata.getDataSource().getConnection()) {
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(connection,1);
        }
        metadata.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1 WHERE RUN_ID='v1'");
        metadata.update("INSERT INTO TSS_BCOMP_FD_1 SELECT * FROM TSS_BCOMP_FULL_RECORD_NEW");
        metadata.update("DELETE FROM TSS_BCOMP_FULL_RECORD_NEW");
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET RUN_ID='replacement'");
        mvc.perform(get("/api/full-archives/v1/query-context").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.keys[0].name").value("CODE"));
        mvc.perform(post("/api/full-archives/v1/record-query").contentType(APPLICATION_JSON)
            .content("{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sides.length()").value(1))
            .andExpect(jsonPath("$.sides[0].parameters[0].value").value(" old "))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"));
    }

    @Test void readbackUsesRemainingFieldsOrOriginalProjectionForExcludedRows() throws Exception {
        publishArchive();
        metadata.update("INSERT INTO TSS_BCOMP_FILTER_RUN_NEW(FILTER_ID,ARCHIVE_RUN_ID,REQUEST_ID,REQUEST_HASH,STATE,CREATED_AT,RULES_JSON,FIELD_COUNTS_JSON) VALUES('selection','v1','request','hash','COMPLETE','20261201120100','[]','{}')");
        metadata.update("INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW VALUES('selection',14,'4','0','[\"CODE\"]',NULL)");
        for(String path:java.util.List.of(RESULT+"/record-query","/api/full-archives/v1/record-query")) {
            String body="{\"version\":\"v1\",\"type\":\"4\",\"sampleNo\":14,\"filterId\":\"selection\"";
            mvc.perform(post(path).contentType(APPLICATION_JSON).content(body+"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].columns.length()").value(2))
                .andExpect(jsonPath("$.sides[0].columns[0].different").value(true))
                .andExpect(jsonPath("$.sides[0].columns[1].different").value(false));
            mvc.perform(post(path).contentType(APPLICATION_JSON).content(body+",\"allFields\":true}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].columns[3].name").value("HIDDEN_NOTE"))
                .andExpect(jsonPath("$.sides[0].columns[0].different").value(true))
                .andExpect(jsonPath("$.sides[0].columns[2].different").value(false));
            mvc.perform(post(path).contentType(APPLICATION_JSON).content(body+",\"queryAllColumns\":true}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].columns[*].name").value(contains("BUSINESS_CODE","SEQ","AMOUNT")))
                .andExpect(jsonPath("$.sides[0].columns[*].different").value(contains(true,false,false)));
            mvc.perform(post(path).contentType(APPLICATION_JSON).content(body.replace("selection","missing")+"}")).andExpect(status().isNotFound());
        }
        metadata.update("UPDATE TSS_BCOMP_FILTER_DETAIL_NEW SET EXCLUDED_FLAG='1',REMAINING_FIELDS_JSON='[]'");
        mvc.perform(post("/api/full-archives/v1/record-query").contentType(APPLICATION_JSON)
            .content("{\"version\":\"v1\",\"type\":\"4\",\"sampleNo\":14,\"filterId\":\"selection\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].columns.length()").value(3));
    }

    @Test void dailyFullApiRoutesNewArchiveRecordsWithoutDtlRows() throws Exception {
        publishArchive();metadata.update("DELETE FROM TSS_BCOMP_DTL_NEW");
        query("4",14,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides.length()").value(2));
        mvc.perform(get(RESULT+"/differences").param("type","4").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleNo").value(14));
    }

    @Test void frozenContextAndVersionedSampleIdentityReachTheHttpApi() throws Exception {
        mvc.perform(get(RESULT+"/query-context").param("version","v1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.available").value(true))
            .andExpect(jsonPath("$.keys[0].name").value("CODE"))
            .andExpect(jsonPath("$.keys[0].label").value("账号"))
            .andExpect(jsonPath("$.keys[1].name").value("SEQ"))
            .andExpect(jsonPath("$.originSql").value("SELECT * FROM "+ORIGIN))
            .andExpect(jsonPath("$.destinationSql").value("SELECT * FROM "+DESTINATION))
            .andExpect(jsonPath("$.origin").doesNotExist()).andExpect(jsonPath("$.endpointFingerprint").doesNotExist());
        mvc.perform(get(RESULT+"/differences").param("type","4").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleNo").value(14))
            .andExpect(jsonPath("$.items[0].detail.keys[0].value").value("old"));
    }

    @Test void decimalDisplayFieldsFollowEachSidesFrozenProjectionAndExcludeKeys() throws Exception {
        source("origin","(SELECT code AS business_code,seq,CAST(amount AS DECIMAL(24,2)) AS left_amount,'1.00' AS ref FROM records) src");
        source("destination","(SELECT CAST(amount AS NUMERIC(24,2)) AS right_ref,code AS business_code,seq,'1.00' AS amount FROM records) src");
        freezeSqlOutputColumns("origin","origin");
        freezeSqlOutputColumns("destination","dest");
        var fields=snapshot.withArray("fields");
        for(int i=0;i<3;i++) ((ObjectNode)fields.get(i)).put("destinationPosition",i+2);
        fields.addObject().put("name","REFERENCE").put("label","参考值").put("key",false).put("comparisonType","1")
            .put("originPosition",4).put("destinationPosition",1);
        save();
        publishArchive();
        for (String path : new String[]{RESULT+"/query-context","/api/full-archives/v1/query-context"}) {
            mvc.perform(get(path).param("version","v1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.decimalFields.origin").value(contains("AMOUNT")))
                .andExpect(jsonPath("$.decimalFields.destination").value(contains("REFERENCE")));
        }
    }

    @Test void usesRawTextTypedNumericsAndOnlyTheSelectedSide() throws Exception {
        metadata.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=20");
        query("3",13,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides.length()").value(1))
            .andExpect(jsonPath("$.sides[0].side").value("origin"))
            .andExpect(jsonPath("$.sides[0].databaseName").value("published origin"))
            .andExpect(jsonPath("$.sides[0].parameters[0].value").value(" old "))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(1));
    }

    @Test void destinationOnlySucceedsWithoutTheOriginEndpoint() throws Exception {
        metadata.update("DELETE FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=10");
        query("2",12,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides.length()").value(1))
            .andExpect(jsonPath("$.sides[0].side").value("destination"))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("22"));
    }

    @Test void defaultQueryKeepsFrozenConditionsAndPhysicalModeIncludesOmittedAliases() throws Exception {
        query("4",14,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides.length()").value(2))
            .andExpect(jsonPath("$.sides[0].columns.length()").value(3))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(1))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"))
            .andExpect(jsonPath("$.sides[1].rows[0][2]").value("22"));
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[3].name").value("HIDDEN_NOTE"))
            .andExpect(jsonPath("$.sides[0].rows[0][3]").value("physical origin"))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(2))
            .andExpect(jsonPath("$.sides[1].rows[0][3]").value("physical dest"));
    }

    @ParameterizedTest @ValueSource(strings={RESULT+"/record-query","/api/full-archives/v1/record-query"})
    void allSqlColumnsReturnEachSidesFrozenOutputIncludingUnconfiguredJoinedColumns(String path) throws Exception {
        String inner="SELECT r.code AS business_code,r.seq,r.amount+f.delta AS amount,f.delta AS extra "
            +"FROM records r JOIN (SELECT 2 AS delta) f ON r.active=1";
        source("origin","(SELECT q.business_code,q.seq,q.amount,q.extra FROM ("+inner+") q) orig");
        source("destination","(SELECT q.extra,q.amount AS \"NetAmount\",q.seq,q.business_code FROM ("+inner+") q) dest");
        freezeSqlOutputColumns("origin","origin");
        freezeSqlOutputColumns("destination","dest");
        var fields=snapshot.path("fields");
        ((ObjectNode)fields.get(0)).put("destinationPosition",4);
        ((ObjectNode)fields.get(1)).put("destinationPosition",3);
        ((ObjectNode)fields.get(2)).put("destinationPosition",2);
        save();
        if (path.startsWith("/api/full-archives")) publishArchive();
        mvc.perform(post(path).contentType(APPLICATION_JSON).content("""
            {"version":"v1","type":"4","sampleNo":14,"queryAllColumns":true}
            """)).andExpect(status().isOk())
            .andExpect(jsonPath("$.queryAllColumns").value(true))
            .andExpect(jsonPath("$.allFields").value(false))
            .andExpect(jsonPath("$.sides.length()").value(2))
            .andExpect(jsonPath("$.sides[0].columns[*].name").value(contains("BUSINESS_CODE","SEQ","AMOUNT","EXTRA")))
            .andExpect(jsonPath("$.sides[0].columns[*].different").value(contains(false,false,true,false)))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(1))
            .andExpect(jsonPath("$.sides[0].rows[0]").value(contains(" old ","1.230","13","2")))
            .andExpect(jsonPath("$.sides[1].columns[*].name").value(contains("EXTRA","NetAmount","SEQ","BUSINESS_CODE")))
            .andExpect(jsonPath("$.sides[1].columns[*].different").value(contains(false,true,false,false)))
            .andExpect(jsonPath("$.sides[1].rows.length()").value(1))
            .andExpect(jsonPath("$.sides[1].rows[0]").value(contains("2","24","1.230","old")));
    }

    private void freezeSqlOutputColumns(String side,String database) throws Exception {
        var frozen=(ObjectNode)snapshot.path(side);
        try (var connection=DriverManager.getConnection("jdbc:h2:"+dir.resolve(database),"sa","rotated");
             var statement=connection.createStatement();
             var empty=statement.executeQuery(frozen.path("sql").textValue()+" WHERE 1=0")) {
            var columns=frozen.putArray("columns");
            var schema=empty.getMetaData();
            for (int i=1;i<=schema.getColumnCount();i++) {
                columns.addObject().put("label",schema.getColumnLabel(i)).put("jdbcType",schema.getColumnType(i))
                    .put("typeName",schema.getColumnTypeName(i));
            }
        }
    }

    @Test void starProjectionKeepsPublishedColumnsAndReportsADroppedColumnPerSide() throws Exception {
        source("origin","(SELECT * FROM records WHERE active=1) src");
        freezeSqlOutputColumns("origin","origin");
        save();
        String body="""
            {"version":"v1","type":"4","sampleNo":14,"queryAllColumns":true}
            """;
        try (var connection=DriverManager.getConnection("jdbc:h2:"+dir.resolve("origin"),"sa","rotated");
             var statement=connection.createStatement()) {
            statement.execute("ALTER TABLE records ADD COLUMN added_after_comparison INT");
        }
        mvc.perform(post(RESULT+"/record-query").contentType(APPLICATION_JSON).content(body)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[*].name").value(contains("CODE","SEQ","AMOUNT","HIDDEN_NOTE","ACTIVE")));
        try (var connection=DriverManager.getConnection("jdbc:h2:"+dir.resolve("origin"),"sa","rotated");
             var statement=connection.createStatement()) {
            statement.execute("ALTER TABLE records DROP COLUMN hidden_note");
        }
        mvc.perform(post(RESULT+"/record-query").contentType(APPLICATION_JSON).content(body)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].errorCode").value("QUERY_SQL_UNSUPPORTED"))
            .andExpect(jsonPath("$.sides[1].rows[0][2]").value("22"));
    }

    @Test void axonWrappedFrozenSqlResolvesCompositeKeysAndHighlightsThePhysicalDifference() throws Exception {
        String generated = """
            (SELECT result_q."ACCOUNT" AS business_code,result_q."REF" AS seq,result_q."CALCULATED" AS amount
             FROM (SELECT k.seq AS ref, CAST(ROUND(k.amount,0) AS INTEGER) AS calculated,"K".code AS account
                   FROM records k WHERE k.active=1) "RESULT_Q") orig
            """.strip();
        source("origin",generated);
        source("destination",generated);
        save();
        query("4",14,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[0].different").value(false))
            .andExpect(jsonPath("$.sides[0].columns[2].different").value(true));
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[0].different").value(false))
            .andExpect(jsonPath("$.sides[0].columns[2].name").value("AMOUNT"))
            .andExpect(jsonPath("$.sides[0].columns[2].different").value(true))
            .andExpect(jsonPath("$.sides[0].columns[3].different").value(false))
            .andExpect(jsonPath("$.sides[0].rows[0][3]").value("physical origin"))
            .andExpect(jsonPath("$.sides[1].rows[0][3]").value("physical dest"));
        query("3",13,true).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].columns[2].different").value(false));
    }

    @Test void physicalHighlightFollowsEachSidesProjectionEvenIfAnotherColumnHasTheLogicalName() throws Exception {
        source("destination","(SELECT code AS business_code,seq,active AS amount FROM records d) result");
        save();
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[2].name").value("AMOUNT"))
            .andExpect(jsonPath("$.sides[0].columns[2].different").value(true))
            .andExpect(jsonPath("$.sides[1].columns[2].name").value("AMOUNT"))
            .andExpect(jsonPath("$.sides[1].columns[2].different").value(false))
            .andExpect(jsonPath("$.sides[1].columns[4].name").value("ACTIVE"))
            .andExpect(jsonPath("$.sides[1].columns[4].different").value(true));
    }

    @ParameterizedTest @ValueSource(strings={RESULT+"/record-query","/api/full-archives/v1/record-query"})
    void physicalModeHighlightsRawTruncatedAmountAndReadsEveryColumnByCompositeUniqueKey(String path) throws Exception {
        String sql="""
            (SELECT result_q.account AS business_code, result_q.seq, result_q.payable AS amount
             FROM (SELECT kd.code AS account, kd.seq,
                          CAST(TRUNC(CAST(kd.raw_amount AS NUMERIC(27,7)),5) AS NUMERIC(27,5)) AS payable
                   FROM records kd) result_q) wrapped
            """.strip();
        for (String side : new String[]{"origin","destination"}) {
            String database=side.equals("origin")?"origin":"dest";
            try (var connection=DriverManager.getConnection("jdbc:h2:"+dir.resolve(database),"sa","rotated");
                 var statement=connection.createStatement()) {
                statement.execute("DELETE FROM records WHERE active=0");
                statement.execute("ALTER TABLE records ADD raw_amount NUMERIC(27,7)");
                statement.execute("UPDATE records SET raw_amount=amount+0.1234567");
                statement.execute("CREATE UNIQUE INDEX records_code_seq ON records(code,seq)");
                statement.execute("INSERT INTO records SELECT code,seq+1,amount,hidden_note,active,raw_amount FROM records WHERE code IS NOT NULL");
            }
            source(side,sql);
            freezeSqlOutputColumns(side,database);
        }
        save();
        if (path.startsWith("/api/full-archives")) publishArchive();
        String body="{\"version\":\"v1\",\"type\":\"4\",\"sampleNo\":14";
        mvc.perform(post(path).contentType(APPLICATION_JSON).content(body+",\"queryAllColumns\":true}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("11.12345"))
            .andExpect(jsonPath("$.sides[1].rows[0][2]").value("22.12345"));
        var physical=mvc.perform(post(path).contentType(APPLICATION_JSON).content(body+",\"allFields\":true}"))
            .andExpect(status().isOk());
        for (int i=0;i<2;i++) {
            String sidePath="$.sides["+i+"]";
            physical.andExpect(jsonPath(sidePath+".rows.length()").value(1))
                .andExpect(jsonPath(sidePath+".columns[*].name").value(contains("CODE","SEQ","AMOUNT","HIDDEN_NOTE","ACTIVE","RAW_AMOUNT")))
                .andExpect(jsonPath(sidePath+".rows[0][3]").value(i==0?"physical origin":"physical dest"))
                .andExpect(jsonPath(sidePath+".rows[0][5]").value(i==0?"11.1234567":"22.1234567"))
                .andExpect(jsonPath(sidePath+".columns[*].different").value(contains(false,false,false,false,false,true)));
        }
    }

    @Test void nestedAmbiguousOrTransformedKeyCannotBeUsedForPhysicalLookup() throws Exception {
        for (String inner : new String[]{
            "SELECT LOWER(k.code) AS account,k.seq,k.amount FROM records k",
            "SELECT k.code AS account,TRUNC(k.seq,1) AS seq,k.amount FROM records k",
            "SELECT k.code AS account,k.seq,k.amount FROM records k JOIN records b ON k.code=b.code",
            "SELECT k.code AS account,k.hidden_note AS account,k.seq,k.amount FROM records k",
            "SELECT k.*,k.code AS account FROM records k"}) {
            source("origin","(SELECT q.account AS business_code,q.seq,q.amount FROM ("+inner+") q) orig");
            save();
            query("3",13,true).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].errorCode").value("LOOKUP_MAPPING_REQUIRED"));
        }
    }

    @Test void physicalModeDoesNotAttributeMultiColumnCalculationsToOneAmount() throws Exception {
        for (String value : new String[]{"TRUNC(r.amount,r.active)","TRUNC(r.amount+r.active,2)"}) {
            source("origin","(SELECT r.code AS business_code,r.seq,"+value+" AS amount FROM records r) src");
            save();
            query("4",14,true).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].columns[*].different").value(contains(false,false,false,false,false)))
                .andExpect(jsonPath("$.sides[1].columns[2].different").value(true));
        }
    }

    @Test void filteringJoinsTraceOnlyQualifiedKeysAndDifferencesOfTheMainTable() throws Exception {
        for (String database : new String[]{"origin","dest"}) {
            try (var connection=DriverManager.getConnection("jdbc:h2:"+dir.resolve(database),"sa","rotated");
                 var statement=connection.createStatement()) {
                statement.execute("CREATE TABLE scope_filter(active INTEGER,amount INTEGER)");
                statement.execute("INSERT INTO scope_filter VALUES(1,77)");
            }
        }
        String joined=" FROM records a LEFT JOIN scope_filter f ON a.active=f.active";
        source("origin","(SELECT q.account AS business_code,q.seq,q.amount FROM (SELECT a.code AS account,a.seq,a.amount"+joined+") q) orig");
        source("destination","(SELECT a.code AS business_code,a.seq,f.amount"+joined+") dest");
        save();
        query("4",14,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[1].rows[0][2]").value("77"));
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns[2].different").value(true))
            .andExpect(jsonPath("$.sides[1].columns[2].different").value(false))
            .andExpect(jsonPath("$.sides[0].rows[0][3]").value("physical origin"))
            .andExpect(jsonPath("$.sides[1].rows[0][3]").value("physical dest"));
        for (String seq : new String[]{"seq","f.active"}) {
            source("origin","(SELECT a.code AS business_code,"+seq+" AS seq,a.amount"+joined+") orig");
            save();
            query("4",14,true).andExpect(jsonPath("$.sides[0].errorCode").value("LOOKUP_MAPPING_REQUIRED"))
                .andExpect(jsonPath("$.sides[0].errorMessage",containsString("SEQ")));
        }
    }

    @Test void joinsNeedAnExplicitPhysicalMappingAndOneSideFailurePreservesTheOther() throws Exception {
        source("origin","(SELECT a.code AS business_code,a.seq,a.amount FROM records a JOIN records b ON a.code=b.code WHERE a.active=1 AND b.active=1) src");
        save();
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].errorCode").value("LOOKUP_MAPPING_REQUIRED"))
            .andExpect(jsonPath("$.sides[1].rows[0][3]").value("physical dest"));
        var lookup = ((ObjectNode)snapshot.get("origin")).putObject("lookup");
        lookup.put("table","PUBLIC.records").putObject("keys").put("CODE","code").put("SEQ","seq");
        save();
        query("4",14,true).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].rows[0][3]").value("physical origin"));
        ((ObjectNode)lookup.get("keys")).put("SEQ","seq -- unsafe");
        save();
        query("3",13,true).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].errorCode").value("LOOKUP_MAPPING_REQUIRED"));
    }

    @Test void explicitNullRemainsAFilterAndUnsupportedKeyTypesNeverUseTextFallback() throws Exception {
        metadata.update("UPDATE TSS_BCOMP_DTL_NEW SET DETAIL_JSON=? WHERE SAMPLE_NO=13",detail(null,null,"1.23",null));
        query("3",13,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].sql",containsString("IS NULL")))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("33"))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(1));
        mvc.perform(post(RESULT+"/record-query").contentType(APPLICATION_JSON).content("""
            {"version":"v1","type":"3","sampleNo":13,"allFields":false,"queryAllColumns":true}
            """)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides.length()").value(1))
            .andExpect(jsonPath("$.sides[0].sql",containsString("IS NULL")))
            .andExpect(jsonPath("$.sides[0].parameters.length()").value(1))
            .andExpect(jsonPath("$.sides[0].rows.length()").value(1))
            .andExpect(jsonPath("$.sides[0].rows[0][2]").value("33"))
            .andExpect(jsonPath("$.sides[0].columns[*].different").value(contains(false,false,false)));
        ((ObjectNode)snapshot.path("origin").path("columns").get(1)).put("jdbcType",2014).put("typeName","TIMESTAMP WITH TIME ZONE");
        save();
        query("3",13,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].errorCode").value("KEY_TYPE_UNSUPPORTED"));
    }

    @Test void rejectsReplacedExpiredMissingAndLegacyDataWithoutOpeningTheBusinessDb() throws Exception {
        mvc.perform(get(RESULT+"/query-context").param("version","old")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("RESULT_REPLACED"));
        query("3",99,false).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SAMPLE_NOT_FOUND"));
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET QUERY_CONTEXT_JSON=NULL");
        mvc.perform(get(RESULT+"/query-context").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
            .andExpect(jsonPath("$.decimalFields").doesNotExist())
            .andExpect(jsonPath("$.unavailableReason",containsString("重新核对")));
        query("3",13,false).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("KEY_LOOKUP_UNAVAILABLE"));
        save();
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAILS_EXPIRED='1'");
        query("3",13,false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESULT_EXPIRED"));
    }
    @Test void publicationExpiryDisablesLookupBeforeCleanupButKeepsFrozenSql() throws Exception {
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET PUBLISHED_AT='20000101000000'");
        mvc.perform(get(RESULT+"/query-context").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
            .andExpect(jsonPath("$.originSql").value("SELECT * FROM "+ORIGIN))
            .andExpect(jsonPath("$.keys[0].name").value("CODE"));
        metadata.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL='jdbc:unreachable'");
        query("3",13,false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESULT_EXPIRED"));
    }

    @Test void changedEndpointCannotUseCurrentConnectionAndInputShapeIsStrict() throws Exception {
        metadata.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_USER='different' WHERE DATABASE_ID=10");
        query("3",13,false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("QUERY_CONTEXT_CHANGED"));
        for (String body : new String[]{
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13,\"sql\":\"SELECT 1\"}",
            "{\"version\":\"v1\",\"type\":3,\"sampleNo\":13}",
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13.0}",
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13,\"allFields\":\"false\"}",
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13,\"queryAllColumns\":\"true\"}",
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":13,\"allFields\":true,\"queryAllColumns\":true}",
            "{\"version\":\"v1\",\"type\":\"3\",\"sampleNo\":0}"}) {
            mvc.perform(post(RESULT+"/record-query").contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        }
    }

    @Test void rejectsWriteLikeAndLockingSourcesWithoutLosingTheOtherSide() throws Exception {
        for (String source : new String[]{"(SELECT * FROM records FOR UPDATE) x",
            "(SELECT * FROM records); DELETE FROM records", "(SELECT code,seq,amount INTO copied FROM records) x",
            "(SELECT csvwrite('"+ dir.resolve("blocked.csv") +"','SELECT 1') AS amount,code,seq FROM records) x"}) {
            source("origin",source);
            save();
            query("4",14,false).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].errorCode").value("QUERY_SQL_UNSUPPORTED"))
                .andExpect(jsonPath("$.sides[1].rows[0][2]").value("22"));
        }
        assertThat(dir.resolve("blocked.csv")).doesNotExist();
    }

    @Test void capsReturnedRowsAndClipsLargeCells() throws Exception {
        try (var conn=DriverManager.getConnection("jdbc:h2:"+dir.resolve("origin"),"sa","rotated");
             var stmt=conn.createStatement()) {
            stmt.execute("INSERT INTO records SELECT ' old ',1.23,11,REPEAT('文',10000),1 FROM SYSTEM_RANGE(1,110)");
        }
        query("3",13,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].hasMore").value(true))
            .andExpect(jsonPath("$.sides[0].truncated").value(true));
        String response=query("3",13,true).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var rows=json.readTree(response).path("sides").get(0).path("rows");
        assertThat(rows.size()).isBetween(1,100);
        assertThat(rows.get(rows.size()-1).get(3).asText().getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(16*1024);
    }

    @Test void rejectsAnActualWritableDatabaseAndDoesNotMistakeAViewForAPhysicalTable() throws Exception {
        String url="jdbc:h2:"+dir.resolve("origin");
        try (var conn=DriverManager.getConnection(url,"sa","rotated");var stmt=conn.createStatement()) {
            stmt.execute("CREATE VIEW public_records AS SELECT code AS business_code,seq,amount FROM records");
        }
        endpoint("origin",10,DRIVER,url);
        save();
        query("3",13,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].errorCode").value("READ_ONLY_UNAVAILABLE"));
        endpoint("origin",10,DRIVER,url+";ACCESS_MODE_DATA=r;IFEXISTS=TRUE");
        source("origin","public_records");
        save();
        query("3",13,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"));
        query("3",13,true).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].errorCode").value("LOOKUP_MAPPING_REQUIRED"));
    }

    @Test void incompleteDiffNamesCannotBecomeAnApparentlyCompleteDefaultProjection() throws Exception {
        var detail=(ObjectNode)json.readTree(detail(" old ","old","1.23","1.23"));
        detail.putArray("queryFields").add("AMOUNT").add("AMOUNT");
        metadata.update("UPDATE TSS_BCOMP_DTL_NEW SET DETAIL_JSON=? WHERE SAMPLE_NO=14",detail.toString());
        query("4",14,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].errorCode").value("QUERY_FIELDS_UNAVAILABLE"));
        query("4",14,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].rows[0][3]").value("physical origin"));
        detail.put("rawKeysAvailable",false);
        metadata.update("UPDATE TSS_BCOMP_DTL_NEW SET DETAIL_JSON=? WHERE SAMPLE_NO=14",detail.toString());
        query("4",14,true).andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.code").value("KEY_LOOKUP_UNAVAILABLE"));
    }

    @Test void rejectsAmbiguousFrozenFieldNamesAndUnknownContextVersions() throws Exception {
        ((ObjectNode)snapshot.path("fields").get(1)).put("name","code");
        save();
        mvc.perform(get(RESULT+"/query-context").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
        ((ObjectNode)snapshot.path("fields").get(1)).put("name","SEQ");
        snapshot.put("version",4294967297L);
        save();
        mvc.perform(get(RESULT+"/query-context").param("version","v1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
    }

    @Test void boundedRowsAreCompleteAndTheExtraRowOnlySetsHasMore() throws Exception {
        try (var conn=DriverManager.getConnection("jdbc:h2:"+dir.resolve("origin"),"sa","rotated");
             var stmt=conn.createStatement()) {
            stmt.execute("INSERT INTO records SELECT ' old ',1.23,11,'short',1 FROM SYSTEM_RANGE(1,110)");
        }
        query("3",13,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].rows.length()").value(100))
            .andExpect(jsonPath("$.sides[0].rows[99].length()").value(5))
            .andExpect(jsonPath("$.sides[0].hasMore").value(true))
            .andExpect(jsonPath("$.sides[0].truncated").value(false));
    }

    @Test void oneSideDeadlinePreservesTheOtherAndCancelsAndClosesItsJdbcResources() throws Exception {
        startService(Duration.ofMillis(1200));
        Gate gate=pausedOrigin(1);
        query("4",14,false).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].errorCode").value("QUERY_TIMEOUT"))
            .andExpect(jsonPath("$.sides[1].rows[0][2]").value("22"));
        assertThat(gate.entered.await(3,TimeUnit.SECONDS)).isTrue();
        assertThat(gate.cancelled.await(3,TimeUnit.SECONDS)).isTrue();
        assertThat(gate.closed.await(3,TimeUnit.SECONDS)).isTrue();
        assertThat(gate.statementClosed.await(3,TimeUnit.SECONDS)).isTrue();
    }

    @Test void limitsConcurrentJdbcQueriesAndReleasesCapacityAfterCompletion() throws Exception {
        var gate=pausedOrigin(4);
        var callers=Executors.newFixedThreadPool(4);
        try {
            var requests=new ArrayList<java.util.concurrent.Future<ResultActions>>();
            for (int i=0;i<4;i++) requests.add(callers.submit(()->query("3",13,false)));
            assertThat(gate.entered.await(6,TimeUnit.SECONDS)).isTrue();
            query("3",13,false).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("QUERY_BUSY"));
            gate.release.countDown();
            for (var request:requests) request.get(5,TimeUnit.SECONDS).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"));
            assertThat(gate.closed.await(3,TimeUnit.SECONDS)).isTrue();
            query("3",13,false).andExpect(status().isOk()).andExpect(jsonPath("$.sides[0].rows[0][2]").value("11"));
        } finally {
            gate.release.countDown();
            callers.shutdownNow();
        }
    }

    @Test void midnightExpiryRejectsRowsBeforeReturningAnAlreadyRunningLookup() throws Exception {
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET PUBLISHED_AT='20261125000000'");
        clock.current=Instant.parse("2026-12-01T15:59:59Z");
        var gate=pausedOrigin(1);
        var caller=Executors.newSingleThreadExecutor();
        try {
            var request=caller.submit(()->query("3",13,false));
            assertThat(gate.entered.await(5,TimeUnit.SECONDS)).isTrue();
            clock.current=Instant.parse("2026-12-01T16:00:00Z");
            gate.release.countDown();
            request.get(5,TimeUnit.SECONDS).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESULT_EXPIRED")).andExpect(jsonPath("$.sides").doesNotExist());
        } finally {
            gate.release.countDown();caller.shutdownNow();
        }
    }

    private static final class MutableClock extends Clock {
        volatile Instant current;
        MutableClock(Instant current){this.current=current;}
        @Override public ZoneId getZone(){return ZoneId.of("Asia/Shanghai");}
        @Override public Clock withZone(ZoneId zone){return Clock.fixed(current,zone);}
        @Override public Instant instant(){return current;}
    }

    @Test void concurrentPublicationReplacesTheVersionBeforeReturningTheRows() throws Exception {
        var gate=pausedOrigin(1);
        var caller=Executors.newSingleThreadExecutor();
        try {
            var request=caller.submit(()->query("3",13,false));
            assertThat(gate.entered.await(5,TimeUnit.SECONDS)).isTrue();
            metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET RUN_ID='v2'");
            gate.release.countDown();
            request.get(5,TimeUnit.SECONDS).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESULT_REPLACED"));
        } finally {
            gate.release.countDown();
            caller.shutdownNow();
        }
    }

    @Test void boundsTextAndBinaryBeforeJdbcInBothQueryModesAndPreservesNativeHeaders() throws Exception {
        String url="jdbc:h2:"+dir.resolve("origin");
        try (var connection=DriverManager.getConnection(url,"sa","rotated");var statement=connection.createStatement()) {
            statement.execute("ALTER TABLE records ADD COLUMN payload BLOB");
            statement.execute("ALTER TABLE records ADD COLUMN extra_label VARCHAR(20)");
            statement.execute("UPDATE records SET hidden_note=REPEAT('文',200000),extra_label='unchanged' WHERE active=1 AND code IS NOT NULL");
            try (var update=connection.prepareStatement("UPDATE records SET payload=? WHERE active=1 AND code IS NOT NULL")) {
                var payload=new byte[256*1024];
                Arrays.fill(payload,(byte)42);
                update.setBytes(1,payload);
                update.executeUpdate();
            }
        }
        var probe=observeTransport(url);
        source("origin","(SELECT code AS business_code,seq,hidden_note AS amount,payload FROM records WHERE active=1) src");
        source("destination","(SELECT code AS business_code,seq,hidden_note AS amount,CAST(NULL AS BLOB) AS payload FROM records) src");
        for (String side:new String[]{"origin","destination"}) {
            var columns=(com.fasterxml.jackson.databind.node.ArrayNode)snapshot.path(side).path("columns");
            ((ObjectNode)columns.get(2)).put("jdbcType",Types.CLOB).put("typeName","CHARACTER LARGE OBJECT");
            columns.addObject().put("label","PAYLOAD").put("jdbcType",Types.BLOB).put("typeName","BINARY LARGE OBJECT");
        }
        ((com.fasterxml.jackson.databind.node.ArrayNode)snapshot.get("fields")).addObject().put("name","PAYLOAD").put("label","Payload")
            .put("key",false).put("comparisonType","1").put("originPosition",4).put("destinationPosition",4);
        save();
        for (boolean physical:new boolean[]{false,true}) {
            probe.reset();
            var result=query("3",13,physical).andExpect(status().isOk())
                .andExpect(jsonPath("$.sides[0].truncated").value(true))
                .andExpect(jsonPath("$.sides[0].columns[2].type").value(physical?"INTEGER":"CHARACTER LARGE OBJECT"))
                .andExpect(jsonPath("$.sides[0].columns["+ (physical?5:3) +"].type").value("BINARY LARGE OBJECT"))
                .andExpect(jsonPath("$.sides[0].rows[0]["+ (physical?5:3) +"]",org.hamcrest.Matchers.startsWith("0x2a2a2a")))
                .andReturn();
            var side=json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("sides").get(0);
            int width=physical?7:4;
            assertThat(side.path("columns").size()).isEqualTo(width);
            assertThat(side.path("rows").get(0).size()).isEqualTo(width);
            if (physical) assertThat(side.path("rows").get(1).get(5).isNull()).isTrue();
            assertThat(probe.maxCellBytes.get()).isPositive().isLessThanOrEqualTo(16*1024+4);
        }
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void marksTextAndBinaryTruncatedOnlyPastTheExactTransportLimit(boolean binary) throws Exception {
        String url="jdbc:h2:"+dir.resolve("origin");
        addPayloadColumn(url);
        String column=binary?"PAYLOAD":"HIDDEN_NOTE";
        var initial=sideBody(query("3",13,true));
        int limit=previewLength(initial.path("sql").asText(),column);
        String update="UPDATE records SET "+column+"=? WHERE code=' old '";
        for (int delta:new int[]{-1,0,1}) {
            int length=limit+delta;
            try (var connection=DriverManager.getConnection(url,"sa","rotated");
                 var statement=connection.prepareStatement(update)) {
                if (binary) statement.setBytes(1,new byte[length]);
                else statement.setString(1,"a".repeat(length));
                statement.executeUpdate();
            }
            var side=sideBody(query("3",13,true));
            assertThat(side.path("truncated").asBoolean())
                .as("%s with length %s and transport limit %s",column,length,limit).isEqualTo(delta>0);
            int displayed=Math.min(length,limit);
            String expected=binary?"0x"+"00".repeat(displayed):"a".repeat(displayed);
            assertThat(side.path("rows").get(0).get(binary?5:3).asText()).isEqualTo(expected);
        }
    }

    @Test void marksActualClientHexClippingAtTheTransportLimit() throws Exception {
        String url="jdbc:h2:"+dir.resolve("origin");
        addPayloadColumn(url);
        source("origin","(SELECT code AS business_code,seq,payload AS amount FROM records WHERE active=1) src");
        ((ObjectNode)snapshot.path("origin").path("columns").get(2))
            .put("jdbcType",Types.BLOB).put("typeName","BINARY LARGE OBJECT");
        save();
        var initial=sideBody(query("3",13,false));
        int limit=previewLength(initial.path("sql").asText(),"AMOUNT");
        assertThat(limit).isEqualTo(8192);
        try (var connection=DriverManager.getConnection(url,"sa","rotated");
             var statement=connection.prepareStatement("UPDATE records SET payload=? WHERE code=' old '")) {
            statement.setBytes(1,new byte[limit]);
            statement.executeUpdate();
        }
        var side=sideBody(query("3",13,false));
        assertThat(side.path("truncated").asBoolean()).isTrue();
        assertThat(side.path("rows").get(0).get(2).asText()).isEqualTo("0x"+"00".repeat(8191));
    }

    private static void addPayloadColumn(String url) throws SQLException {
        try (var connection=DriverManager.getConnection(url,"sa","rotated");var statement=connection.createStatement()) {
            statement.execute("ALTER TABLE records ADD COLUMN payload BLOB");
        }
    }

    private JsonNode sideBody(ResultActions action) throws Exception {
        return json.readTree(action.andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8)).path("sides").get(0);
    }

    private static int previewLength(String sql,String column) {
        String prefix="SUBSTRING(rq_transport.\""+column+"\",1,";
        int index=sql.indexOf(prefix);
        assertThat(index).as("bounded SQL for %s",column).isNotNegative();
        int start=index+prefix.length();
        return Integer.parseInt(sql.substring(start,sql.indexOf(')',start)));
    }

    @Test void keepsDriverBufferingBoundedAcrossWideRowsWithoutDroppingColumns() throws Exception {
        String url="jdbc:h2:"+dir.resolve("origin");
        int extra=70;
        try (var connection=DriverManager.getConnection(url,"sa","rotated");var statement=connection.createStatement()) {
            var assignments=new ArrayList<String>();
            for (int i=0;i<extra;i++) {
                statement.execute("ALTER TABLE records ADD COLUMN extra_"+i+" CLOB");
                assignments.add("extra_"+i+"=REPEAT('x',25000)");
            }
            statement.execute("INSERT INTO records(code,seq,amount,active) SELECT ' old ',1.23,11,1 FROM SYSTEM_RANGE(1,12)");
            statement.execute("UPDATE records SET "+String.join(",",assignments)+" WHERE code IS NOT NULL");
        }
        var probe=observeTransport(url);
        var result=query("3",13,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].columns.length()").value(5+extra))
            .andExpect(jsonPath("$.sides[0].rows[0].length()").value(5+extra))
            .andExpect(jsonPath("$.sides[0].truncated").value(true)).andReturn();
        assertThat(result.getResponse().getContentAsByteArray().length).isLessThan(1024*1024+1024);
        assertThat(probe.maxRowBytes.get()).isPositive().isLessThanOrEqualTo(1024*1024);
        assertThat(probe.totalBytes.get()).isPositive().isLessThanOrEqualTo(1024*1024);
    }

    @Test void mysqlPhysicalKeyMatchingUsesActualColumnSpellingFromMetadata() throws Exception {
        String url="jdbc:h2:"+dir.resolve("mysqlstyle")+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        try (var connection=DriverManager.getConnection(url,"sa","rotated");var statement=connection.createStatement()) {
            statement.execute("CREATE SCHEMA mysqlstyle");
            statement.execute("CREATE TABLE mysqlstyle.records(account_id VARCHAR(20),seq DECIMAL(8,3),amount INT,hidden_note CLOB)");
            statement.execute("INSERT INTO mysqlstyle.records VALUES(' old ',1.23,11,'lowercase physical key')");
        }
        endpoint("origin",10,MySqlStyleH2Driver.class.getName(),url+";ACCESS_MODE_DATA=r;IFEXISTS=TRUE");
        source("origin","(SELECT ACCOUNT_ID AS business_code,SEQ,amount FROM records) src");
        var lookup=((ObjectNode)snapshot.get("origin")).putObject("lookup");
        lookup.put("table","records").putObject("keys").put("CODE","ACCOUNT_ID").put("SEQ","SEQ");
        save();
        query("3",13,true).andExpect(status().isOk())
            .andExpect(jsonPath("$.sides[0].rows[0][3]").value("lowercase physical key"))
            .andExpect(jsonPath("$.sides[0].sql",containsString("rq_row.\"account_id\" = ?")));
    }

    private WireProbe observeTransport(String url) throws Exception {
        endpoint("origin",10,TransportH2Driver.class.getName(),url+";ACCESS_MODE_DATA=r;IFEXISTS=TRUE");
        var probe=new WireProbe();
        TransportH2Driver.probe=probe;
        save();
        return probe;
    }

    private static final class WireProbe {
        final AtomicLong maxCellBytes=new AtomicLong(), maxRowBytes=new AtomicLong(),totalBytes=new AtomicLong();

        void reset() {
            maxCellBytes.set(0);
            maxRowBytes.set(0);
            totalBytes.set(0);
        }

        void observe(ResultSet result) throws SQLException {
            var meta=result.getMetaData();
            long bytes=0;
            for (int i=1;i<=meta.getColumnCount();i++) {
                long cellBytes;
                int type=meta.getColumnType(i);
                if (type==Types.BLOB || type==Types.BINARY || type==Types.VARBINARY || type==Types.LONGVARBINARY) {
                    byte[] value=result.getBytes(i);
                    cellBytes=value==null?0:value.length;
                } else {
                    String value=result.getString(i);
                    cellBytes=value==null?0:value.getBytes(StandardCharsets.UTF_8).length;
                }
                maxCellBytes.accumulateAndGet(cellBytes,Math::max);
                bytes+=cellBytes;
            }
            maxRowBytes.accumulateAndGet(bytes,Math::max);
            totalBytes.addAndGet(bytes);
        }
    }

    public static final class TransportH2Driver extends org.h2.Driver {
        static volatile WireProbe probe;

        @Override public Connection connect(String url,Properties properties) throws SQLException {
            var wire=probe;
            return proxy(Connection.class,super.connect(url,properties),(method,args,value)->{
                if (!(value instanceof PreparedStatement statement)) return value;
                return proxy(PreparedStatement.class,statement,(call,parameters,answer)->{
                    if (!(answer instanceof ResultSet result) || !call.getName().equals("executeQuery")) return answer;
                    return proxy(ResultSet.class,result,(read,ignored,found)->{
                        if (read.getName().equals("next") && Boolean.TRUE.equals(found)) wire.observe(result);
                        return found;
                    });
                });
            });
        }
    }

    public static final class MySqlStyleH2Driver extends org.h2.Driver {
        @Override public Connection connect(String url,Properties properties) throws SQLException {
            var connection=super.connect(url,properties);
            return proxy(Connection.class,connection,(method,args,value)->{
                if (value instanceof DatabaseMetaData metadata)
                    return proxy(DatabaseMetaData.class,metadata,(call,parameters,answer)->switch (call.getName()) {
                        case "getDatabaseProductName" -> "MySQL";
                        case "storesLowerCaseIdentifiers", "storesUpperCaseIdentifiers" -> false;
                        default -> answer;
                    });
                if (method.getName().equals("createStatement") && value instanceof Statement statement)
                    return Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Statement.class},(wrapped,call,parameters)->{
                        if (call.getName().equals("execute") && parameters!=null
                            && "START TRANSACTION READ ONLY".equals(parameters[0])) {
                            if (!connection.getMetaData().isReadOnly()) throw new SQLException("Test database is writable");
                            return false;
                        }
                        return PausedH2Driver.invoke(statement,call,parameters);
                    });
                return value;
            });
        }
    }

    @FunctionalInterface interface JdbcResult {
        Object after(Method method,Object[] args,Object value) throws Throwable;
    }

    private static <T> T proxy(Class<T> type,T actual,JdbcResult result) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},
            (wrapper,method,args)->result.after(method,args,PausedH2Driver.invoke(actual,method,args))));
    }

    private Gate pausedOrigin(int workers) throws Exception {
        String url=metadata.queryForObject("SELECT DATABASE_URL FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=10",String.class);
        endpoint("origin",10,PausedH2Driver.class.getName(),url);
        save();
        var gate=new Gate(workers);
        PausedH2Driver.gate=gate;
        return gate;
    }

    private void endpoint(String side,int id,String driver,String url) throws Exception {
        metadata.update("UPDATE TSS_BCOMP_DATABASE_CONFIG_NEW SET DATABASE_URL=?,DATABASE_DRIVER=? WHERE DATABASE_ID=?",url,driver,id);
        ((ObjectNode)snapshot.get(side)).put("endpointFingerprint",fingerprint(driver,url));
    }

    private static final class Gate {
        final CountDownLatch entered;
        final CountDownLatch cancelled=new CountDownLatch(1);
        final CountDownLatch closed;
        final CountDownLatch statementClosed;
        final CountDownLatch release=new CountDownLatch(1);

        Gate(int workers) {
            entered=new CountDownLatch(workers);
            closed=new CountDownLatch(workers);
            statementClosed=new CountDownLatch(workers);
        }
    }

    /** Pauses the actual external H2 JDBC statement while leaving connection and data behavior real. */
    public static final class PausedH2Driver extends org.h2.Driver {
        static volatile Gate gate;

        @Override public Connection connect(String url,Properties properties) throws SQLException {
            var actual=super.connect(url,properties);
            var pause=gate;
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},
                (proxy,method,args)->{
                    Object value=invoke(actual,method,args);
                    if (method.getName().equals("close")) pause.closed.countDown();
                    if (!(value instanceof PreparedStatement statement) || ((String)args[0]).contains("rq_schema")) return value;
                    return Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{PreparedStatement.class},
                        (prepared,call,parameters)->{
                            switch (call.getName()) {
                                case "executeQuery" -> {
                                    pause.entered.countDown();
                                    if (!pause.release.await(12,TimeUnit.SECONDS) || pause.cancelled.getCount()==0)
                                        throw new SQLTimeoutException();
                                }
                                case "cancel" -> {
                                    pause.cancelled.countDown();
                                    pause.release.countDown();
                                }
                                case "close" -> pause.statementClosed.countDown();
                                default -> {}
                            }
                            return invoke(statement,call,parameters);
                        });
                });
        }

        private static Object invoke(Object target,Method method,Object[] args) throws Throwable {
            try { return method.invoke(target,args); }
            catch (InvocationTargetException error) { throw error.getCause(); }
        }
    }

    private String external(String name, String code, String amount) throws Exception {
        String url="jdbc:h2:"+dir.resolve(name).toAbsolutePath();
        try (var conn=DriverManager.getConnection(url,"sa","rotated");
             var stmt=conn.createStatement()) {
            stmt.execute("CREATE TABLE records(code VARCHAR(20),seq DECIMAL(8,3),amount INT,hidden_note CLOB,active INT)");
            stmt.execute("INSERT INTO records VALUES('"+code+"',1.230,"+amount+",'physical "+name+"',1),"
                +"('"+code+"',1.230,99,'excluded by frozen conditions',0),(NULL,1.230,33,NULL,1)");
        }
        return url+";ACCESS_MODE_DATA=r;IFEXISTS=TRUE";
    }

    private void side(String side,String source,String url) throws Exception {
        var n=snapshot.putObject(side);
        n.put("endpointFingerprint",fingerprint(DRIVER,url));
        n.set("columns",json.readTree("""
            [{"label":"BUSINESS_CODE","jdbcType":12,"typeName":"CHARACTER VARYING"},
             {"label":"SEQ","jdbcType":3,"typeName":"DECIMAL"},
             {"label":"AMOUNT","jdbcType":4,"typeName":"INTEGER"}]
            """));
        source(side,source);
    }

    private static String fingerprint(String driver,String url) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest((driver+"\n"+url+"\nsa").getBytes(StandardCharsets.UTF_8)));
    }

    private void source(String side,String source) {
        ((ObjectNode)snapshot.get(side)).put("source",source).put("sql","SELECT * FROM "+source);
    }

    private String detail(String originCode,String destinationCode,String originSeq,String destinationSeq) {
        var detail=json.createObjectNode().put("rawKeysAvailable",true).put("queryFieldsAvailable",true);
        detail.putArray("queryFields").add("AMOUNT");
        detail.putArray("fields").addObject().put("name","AMOUNT").put("originValue","11").put("destinationValue","22");
        var keys=detail.putArray("keys");
        keys.addObject().put("name","CODE").put("label","账号").put("value","old").put("originRawValue",originCode).put("destinationRawValue",destinationCode);
        keys.addObject().put("name","SEQ").put("label","流水").put("value","1.23").put("originRawValue",originSeq).put("destinationRawValue",destinationSeq);
        return detail.toString();
    }

    private void save() {
        metadata.update("UPDATE TSS_BCOMP_RESULT_NEW SET QUERY_CONTEXT_JSON=?",snapshot.toString());
    }

    private ResultActions query(String type,long sampleNo,boolean allFields) throws Exception {
        var body=json.createObjectNode().put("version","v1").put("type",type).put("sampleNo",sampleNo).put("allFields",allFields);
        return mvc.perform(post(RESULT+"/record-query").contentType(APPLICATION_JSON).content(body.toString()));
    }
}
