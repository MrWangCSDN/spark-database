package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.metadata.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.*;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FullArchiveApiTest {
    DriverManagerDataSource source; JdbcTemplate jdbc; FullArchiveRepository archives; MockMvc mvc;
    static final Clock CLOCK=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
    @BeforeEach void setup() {
        source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=500","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc=new JdbcTemplate(source);
        archives=new FullArchiveRepository(source,new ObjectMapper(),MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),CLOCK);
        mvc=MockMvcBuilders.standaloneSetup(new FullArchiveController(archives,null,new ObjectMapper()))
            .setControllerAdvice(new ApiExceptionHandler()).build();
        header("run1","20261201110000"); header("run2","20261201120000");
        record("run1",2147483650L,"[\"amount\",\"name\"]"); record("run2",1,"[\"amount\",\"name\"]");
    }
    void header(String run,String published) {
        jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CONFIGURATION_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,FULL_ARCHIVE_VERSION) VALUES(34,'20261117',?,'20261201','b','D','table',1,1,0,0,0,1,-1,0,0,1,?,1)",run,published);
    }
    void record(String run,long no,String fields) {
        jdbc.update("INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,FIELDS_JSON,DETAIL_JSON,PATTERN_ID) VALUES(?,?,'4','key',?,?,?)",run,no,fields,
            "{\"fields\":[{\"name\":\"amount\",\"originValue\":\"1\",\"destinationValue\":\"1.1\"},{\"name\":\"name\",\"originValue\":\"a\",\"destinationValue\":\"b\"}],\"queryFieldsAvailable\":true,\"queryFields\":[\"id\",\"amount\",\"name\"]}","a".repeat(64));
    }
    private void publishDailyRun2() {
        jdbc.update("INSERT INTO TSS_BCOMP_RESULT_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,FULL_ARCHIVE_VERSION) SELECT BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,FULL_ARCHIVE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='run2'");
    }
    @Test void ordinarySampleRetentionCannotShortenIndependentSevenDayFullArchives() {
        publishDailyRun2();
        var repository=new DailyResultRepository(jdbc.getDataSource(),new ObjectMapper());
        assertThat(repository.expire("20261202120000")).isZero();
        assertThat(repository.exact(34,"20261117").detailsExpired()).isEqualTo("0");
        assertThat(archives.exact("run2").differentSamples()).isEqualTo(1);
    }

    @Test void listsAllSameDayVersionsWithoutCurrentConfigurationOrDailyRows() throws Exception {
        mvc.perform(get("/api/full-archives").param("configurationId","34").param("date","20261117").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].runId").value("run2"));
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleNo").value(2147483650L));
    }
    @Test void expiredArchiveIsHiddenAndDirectReadIsGoneEvenBeforeCleanup() throws Exception {
        header("expired","20261124235959");header("boundary","20261125000000");
        mvc.perform(get("/api/full-archives")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3));
        mvc.perform(get("/api/full-archives/expired")).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("ARCHIVE_EXPIRED"));
        mvc.perform(get("/api/full-archives/boundary")).andExpect(status().isOk());
    }

    @Test void eachHistoricalRunReadsItsPublishedStorageDespiteSharingTheConfigurationId() throws Exception {
        try(var connection=source.getConnection()) {
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(connection,34);
        }
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1,QUERY_CONTEXT_JSON=? WHERE RUN_ID='run2'","{\"version\":1,\"fields\":[{\"name\":\"amount\",\"comparisonType\":\"2\"},{\"name\":\"name\",\"comparisonType\":\"1\"}]}");
        jdbc.update("INSERT INTO TSS_BCOMP_FD_34 SELECT * FROM TSS_BCOMP_FULL_RECORD_NEW WHERE RUN_ID='run2'");
        jdbc.update("UPDATE TSS_BCOMP_FD_34 SET ORIGIN_ROW_JSON='[\"1\",\"a\"]', DESTINATION_ROW_JSON='[\"1.1\",\"b\"]' WHERE RUN_ID='run2'");
        jdbc.update("DELETE FROM TSS_BCOMP_FULL_RECORD_NEW WHERE RUN_ID='run2'");
        mvc.perform(get("/api/full-archives/run1/storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.tableName").value("TSS_BCOMP_FULL_RECORD_NEW")).andExpect(jsonPath("$.ready").value(true));
        mvc.perform(get("/api/full-archives/run2/storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.tableName").value("TSS_BCOMP_FD_34")).andExpect(jsonPath("$.ready").value(true));
        mvc.perform(get("/api/full-archives/run2/differences").param("type","4")).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].sampleNo").value(1));
        mvc.perform(get("/api/full-archives/run2/field-patterns")).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].differentCount").value(1)).andExpect(jsonPath("$[0].fields[0]").value("amount"));
        assertThat(archives.export("run2",null).fields()).containsEntry("amount",1L);
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].sampleNo").value(2147483650L));
    }
    @Test void archiveGetsReadWhileFilterVersionPublicationHoldsTheArchiveRowLock() throws Exception {
        filter();
        try(var connection=source.getConnection();var statement=connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.executeUpdate("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET LAST_FILTER_ID='f1' WHERE RUN_ID='run1'");
            try {
                mvc.perform(get("/api/full-archives/run1/differences").param("type","4").param("filterId","f1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleNo").value(2147483650L));
                mvc.perform(get("/api/full-archives/run1/field-patterns").param("filterId","f1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].fields[0]").value("name"));
                mvc.perform(get("/api/full-archives/run1/filter-export").param("filterId","f1")).andExpect(status().isOk());
            } finally {
                connection.rollback();
            }
        }
    }

    @Test void listCountAndPageSeeTheSameSnapshotDuringPublication() {
        var observed=afterSelect("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW",
            ()->header("published-between-reads","20261201115900"));
        var page=observed.list(0,20,null,null);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).extracting(DailyResultSummary::runId).containsExactly("run2","run1");
        assertThat(archives.list(0,20,null,null).total()).isEqualTo(3);
    }

    @Test void dailySampleBrowsingDoesNotWaitForAnUncommittedPublication() throws Exception {
        publishDailyRun2();
        var daily=new DailyResultRepository(source,new ObjectMapper(),MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),CLOCK);
        try(var connection=source.getConnection();var writer=connection.createStatement()) {
            connection.setAutoCommit(false);
            writer.executeUpdate("UPDATE TSS_BCOMP_RESULT_NEW SET RUN_ID='pending' WHERE RUN_ID='run2'");
            try {
                assertThat(daily.fieldPatterns(34,"20261117","run2"))
                    .extracting(DailyResultRepository.FieldPatternResult::patternId).containsExactly("a".repeat(64));
                var result=daily.samples(34,"20261117","4","run2",null,0,1);
                assertThat(result.summary().runId()).isEqualTo("run2");
                assertThat(result.items()).extracting(DailyResultRepository.Sample::sampleNo).containsExactly(1L);
            } finally {
                connection.rollback();
            }
        }
    }

    @Test void sparseDedicatedPagesSeekByLongIdWithoutRecountingOrJoiningAnUnchangedFilter() throws Exception {
        record("run2",300,"[\"amount\",\"name\"]");
        record("run2",2147483650L,"[\"amount\",\"name\"]");
        prepareDedicatedRun2();
        String filter=archives.effectiveFilter("run2",null,false);
        var queries=new ArrayList<String>();
        var observed=observedQueries(queries::add);
        var next=observed.samples("run2","4",filter,"remaining",null,1,1,300L);
        assertThat(next.total()).isEqualTo(3);
        assertThat(next.items()).extracting(DailyResultRepository.Sample::sampleNo).containsExactly(2147483650L);
        assertThat(next.items().get(0).detail().path("queryFields").toString()).isEqualTo("[\"amount\",\"name\"]");
        assertThat(queries).noneMatch(sql->sql.contains("QUERY_CONTEXT_JSON") || sql.contains("SELECT *"));
        assertThat(queries).filteredOn(sql->sql.contains("FROM TSS_BCOMP_FULL_ARCHIVE_NEW")).hasSize(1);
        assertThat(queries).filteredOn(sql->sql.contains("FROM TSS_BCOMP_FILTER_RUN_NEW")).hasSize(1);
        var revision=jdbc.queryForObject("SELECT REQUEST_HASH FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=?",String.class,filter);
        assertThat(next.summary().current().revision()).isEqualTo(revision);
        assertThat(next.summary().current().ignoreSqlAllowed()).isFalse();
        assertThat(next.summary().current().summary().filterId()).isEqualTo(filter);
        assertThat(queries).filteredOn(sql->sql.contains("TSS_BCOMP_FD_34")).singleElement().satisfies(sql->
            assertThat(sql).contains("r.DIFF_NO>?").doesNotContain("COUNT("," OFFSET ","JOIN TSS_BCOMP_FILTER_DETAIL_NEW"));
        assertThat(observed.samples("run2","4",filter,"remaining",null,1,1).items())
            .extracting(DailyResultRepository.Sample::sampleNo).containsExactly(300L);
        mvc.perform(get("/api/full-archives/run2/differences").param("type","4").param("filterId",filter)
            .param("afterDiffNo","2147483650")).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0))
            .andExpect(jsonPath("$.total").value(3));
        mvc.perform(get("/api/full-archives/run2/differences").param("type","4").param("afterDiffNo","-1")).andExpect(status().isBadRequest());
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void remainingGroupCanBypassFilterRowsOnlyWhenItCoversTheCategory(boolean wholeCategory) throws Exception {
        record("run2",300,"[\"amount\",\"name\"]");
        record("run2",2147483650L,"[\"name\",\"amount\"]");
        if(!wholeCategory)record("run2",400,"[\"name\"]");
        prepareDedicatedRun2();
        String filter=archives.effectiveFilter("run2",null,false);
        var queries=new ArrayList<String>();
        var observed=observedQueries(queries::add);
        // The filter hashes sorted field names independently of the original Spark pattern ID.
        String remainingPattern=archives.patterns("run2",filter,"remaining").get(0).patternId();
        assertThat(remainingPattern).isNotEqualTo("a".repeat(64));
        var grouped=observed.samples("run2","4",filter,"remaining",remainingPattern,1,1,300L);
        assertThat(grouped.total()).isEqualTo(3);
        assertThat(grouped.items()).extracting(DailyResultRepository.Sample::sampleNo).containsExactly(2147483650L);
        assertThat(grouped.items().get(0).detail().path("queryFields").toString()).isEqualTo("[\"amount\",\"name\"]");
        assertThat(queries).filteredOn(sql->sql.contains("FROM TSS_BCOMP_FILTER_PATTERN_NEW")).hasSize(1);
        var rowSql=queries.stream().filter(sql->sql.contains("TSS_BCOMP_FD_34")).findFirst().orElseThrow();
        if(wholeCategory) {
            assertThat(rowSql).contains("r.DIFF_NO>?").doesNotContain("TSS_BCOMP_FILTER_DETAIL_NEW","PATTERN_ID"," OFFSET ");
        } else {
            assertThat(rowSql).containsSubsequence("FROM (SELECT f.DIFF_NO FROM TSS_BCOMP_FILTER_DETAIL_NEW f",
                "f.REMAINING_PATTERN_ID=?", "f.DIFF_NO>?", "ORDER BY f.DIFF_NO FETCH FIRST ? ROWS ONLY)",
                "JOIN TSS_BCOMP_FD_34 r ON r.RUN_ID=? AND r.DIFF_NO=p.DIFF_NO").doesNotContain(" OFFSET ");
        }
        for(var dbType:MetadataDbType.values()) {
            var repository=new FullArchiveRepository(source,new ObjectMapper(),MetadataSqlDialect.forType(dbType),CLOCK);
            var third=repository.samples("run2","4",filter,"remaining",remainingPattern,2,1);
            assertThat(third.items()).extracting(DailyResultRepository.Sample::sampleNo).containsExactly(2147483650L);
        }
        queries.clear();
        var unknown=observed.samples("run2","4",filter,"remaining","f".repeat(64),0,10);
        assertThat(unknown.total()).isZero();
        assertThat(unknown.items()).isEmpty();
        assertThat(queries).noneMatch(sql->sql.contains("TSS_BCOMP_FD_34"));
    }

    private void prepareDedicatedRun2() throws SQLException {
        try(var connection=source.getConnection()) {
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(connection,34);
        }
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1,QUERY_CONTEXT_JSON=? WHERE RUN_ID='run2'",
            "{\"version\":1,\"fields\":[{\"name\":\"amount\",\"comparisonType\":\"2\"},{\"name\":\"name\",\"comparisonType\":\"1\"}]}");
        jdbc.update("INSERT INTO TSS_BCOMP_FD_34 SELECT * FROM TSS_BCOMP_FULL_RECORD_NEW WHERE RUN_ID='run2'");
        jdbc.update("UPDATE TSS_BCOMP_FD_34 SET ORIGIN_ROW_JSON='[\"1\",\"a\"]',DESTINATION_ROW_JSON='[\"1.1\",\"b\"]'");
    }

    @Test void queryContextCanReadTheArchiveSnapshotWhileCleanupRemovesTheOriginal() {
        var observed=afterSelect("SELECT * FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",
            ()->jdbc.update("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='run1'"));
        assertThat(observed.queryRun("run1").summary().runId()).isEqualTo("run1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='run1'",Long.class)).isZero();
    }

    private FullArchiveRepository afterSelect(String prefix,Runnable write) {
        var written=new AtomicBoolean();
        return observedQueries(sql->{if(sql.startsWith(prefix)&&written.compareAndSet(false,true))write.run();});
    }

    private FullArchiveRepository observedQueries(java.util.function.Consumer<String> selectedSql) {
        var observed=new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException {
                var connection=source.getConnection();
                return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                    Object result=invoke(connection,method,args);
                    if(!(result instanceof PreparedStatement statement)) return result;
                    String sql=(String)args[0];
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),new Class<?>[]{PreparedStatement.class},(p,m,params)->{
                        Object selected=invoke(statement,m,params);
                        if(m.getName().equals("executeQuery"))selectedSql.accept(sql);
                        return selected;
                    });
                });
            }
            @Override public Connection getConnection(String username,String password) throws SQLException {return getConnection();}
        };
        return new FullArchiveRepository(observed,new ObjectMapper(),MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),CLOCK);
    }

    private static Object invoke(Object target,Method method,Object[] args) throws Throwable {
        try {return method.invoke(target,args);}
        catch(InvocationTargetException error) {throw error.getCause();}
    }
    void filter() {
        jdbc.update("INSERT INTO TSS_BCOMP_FILTER_RUN_NEW(FILTER_ID,ARCHIVE_RUN_ID,REQUEST_ID,REQUEST_HASH,STATE,CREATED_AT,RULES_JSON,FIELD_COUNTS_JSON) VALUES('f1','run1','request','hash','COMPLETE','20261201120100','[]','{\"name\":1}')");
        jdbc.update("INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW VALUES('f1',2147483650,'4','0','[\"name\"]',?)","b".repeat(64));
        jdbc.update("INSERT INTO TSS_BCOMP_FILTER_PATTERN_NEW VALUES('f1',?,'[\"name\"]',1)","b".repeat(64));
    }
    @Test void fieldExemptionChangesDerivedProjectionButPreservesOriginalAndArchiveBoundary() throws Exception {
        filter();
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4").param("filterId","f1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].detail.fields.length()").value(1))
            .andExpect(jsonPath("$.items[0].detail.fields[0].name").value("name"));
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].detail.fields.length()").value(2));
        mvc.perform(get("/api/full-archives/run2/differences").param("type","4").param("filterId","f1"))
            .andExpect(status().isNotFound());
        mvc.perform(get("/api/full-archives/run1/field-patterns").param("filterId","f1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].fields[0]").value("name"));
    }
    @Test void excludedViewShowsOriginalFieldsAndRemainingViewOmitsRecord() throws Exception {
        filter();jdbc.update("UPDATE TSS_BCOMP_FILTER_DETAIL_NEW SET EXCLUDED_FLAG='1',REMAINING_FIELDS_JSON='[]'");
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4").param("filterId","f1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4").param("filterId","f1").param("view","excluded"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].detail.fields.length()").value(2));
    }

    @Test void allViewUsesOriginalPatternAndOriginalFieldsOnPartiallyExemptRows() throws Exception {
        filter();
        mvc.perform(get("/api/full-archives/run1/field-patterns").param("filterId","f1").param("view","all"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].patternId").value("a".repeat(64)))
            .andExpect(jsonPath("$[0].fields[0]").value("amount"))
            .andExpect(jsonPath("$[0].fields[1]").value("name"));
        mvc.perform(get("/api/full-archives/run1/differences").param("type","4").param("filterId","f1")
                .param("view","all").param("patternId","a".repeat(64)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].detail.fields[0].name").value("amount"))
            .andExpect(jsonPath("$.items[0].detail.fields[1].name").value("name"));
    }

    @Test void the128thCombinationIsRepresentedByOther() throws Exception {
        var rows=new ArrayList<Object[]>();
        for(int i=0;i<127;i++) rows.add(new Object[]{i+2L,"[\"f"+i+"\"]",String.format(java.util.Locale.ROOT,"%064x",i)});
        jdbc.batchUpdate("""
            INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,FIELDS_JSON,DETAIL_JSON,PATTERN_ID)
            VALUES('run2',?,'4',?,'{}',?)
            """,rows);
        mvc.perform(get("/api/full-archives/run2/field-patterns"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(128))
            .andExpect(jsonPath("$[127].patternId").value("__OTHER__"))
            .andExpect(jsonPath("$[127].differentCount").value(1))
            .andExpect(jsonPath("$[127].collapsedPatternCount").value(1));
    }
    @Test void filtersExportsPreserveExactLongCountsAndFrozenRules() throws Exception {
        filter();
        byte[] bytes=mvc.perform(get("/api/full-archives/run1/filter-export").param("filterId","f1"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
            assertThat(book.getSheet("统计")).isNotNull();assertThat(book.getSheet("字段统计")).isNotNull();assertThat(book.getSheet("规则命中")).isNotNull();
            assertThat(book.getSheet("字段统计").getRow(1).getCell(0).getStringCellValue()).isEqualTo("name");
        }
    }

    @Test void exportIdentifiesTheRunAndSelectedVersionInFilenameAndWorkbook() throws Exception {
        filter();
        jdbc.update("""
            INSERT INTO TSS_BCOMP_FILTER_RUN_NEW(FILTER_ID,ARCHIVE_RUN_ID,REQUEST_ID,REQUEST_HASH,STATE,CREATED_AT,RULES_JSON,FIELD_COUNTS_JSON)
            VALUES('f2','run1','request-2','hash-2','COMPLETE','20261201120200','[]','{}')
            """);
        for(String version:new String[]{"f1","f2","raw"}) {
            var request=get("/api/full-archives/run1/filter-export");
            if(!"raw".equals(version)) request.param("filterId",version);
            var bytes=mvc.perform(request).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                    .string("Content-Disposition","attachment; filename=\"full-archive-run1-"+version+".xlsx\""))
                .andReturn().getResponse().getContentAsByteArray();
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
                var labels=new java.util.HashMap<String,String>();
                for(var row:book.getSheet("统计")) labels.put(row.getCell(0).getStringCellValue(),row.getCell(1).toString());
                assertThat(labels).containsEntry("运行版本","run1").containsEntry("过滤版本",version);
            }
        }
    }
}
