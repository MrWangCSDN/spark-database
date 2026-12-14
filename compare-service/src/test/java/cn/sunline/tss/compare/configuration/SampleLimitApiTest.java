package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SampleLimitApiTest {
    private static final String PATH="/api/configurations/1/sample-limit";
    private final AtomicInteger reloads=new AtomicInteger();
    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach void setUp() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE old_t(ID INT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE new_t(ID INT PRIMARY KEY)");
        jdbc.update("""
            INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION)
            VALUES(1,'old',?,'sa','','org.h2.Driver','0'),(2,'new',?,'sa','','org.h2.Driver','0')
            """,source.getUrl(),source.getUrl());
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_TYPE,BCOMP_SAMPLE_LIMIT) VALUES(1,'acct_master','2',37)");
        jdbc.update("""
            INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL)
            VALUES(1,1,2,'select id from old_t','select id from new_t')
            """);
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_INDEX_FLAG) VALUES(1,'id','1')");
        mvc=MockMvcBuilders.standaloneSetup(new ConfigurationController(
            new ConfigurationService(new ConfigurationRepository(source,30),reloads::incrementAndGet)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void filtersFullCandidatesBeforePagingAndBlocksBoundModeChanges() throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_SAMPLE_LIMIT) VALUES(2,'2',-1)");
        mvc.perform(get("/api/configurations").param("fullOnly","true").param("size","1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].bcompIndex").value(2));
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=-1 WHERE BCOMP_INDEX=1");
        jdbc.update("INSERT INTO TSS_BCOMP_FILTER_RULE_NEW VALUES('r','rule','1=1','ROW','[]','0',1,'20261201000000','20261201000000')");
        jdbc.update("INSERT INTO TSS_BCOMP_FILTER_BIND_NEW VALUES('r',1)");
        mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":null}")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CONFIGURATION_HAS_IGNORE_RULES"));
    }

    @Test void persistsFullSampleAndInheritedLimitsAndReturnsThemInGet() throws Exception {
        for(int limit:new int[]{-1,0,10000}) {
            mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":"+limit+"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(true))
                .andExpect(jsonPath("$.cacheRefreshed").value(true))
                .andExpect(jsonPath("$.configuration.basic.sampleLimit").value(limit));
            mvc.perform(get("/api/configurations/1")).andExpect(status().isOk()).andExpect(jsonPath("$.basic.sampleLimit").value(limit));
            mvc.perform(get("/api/configurations")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleLimit").value(limit));
        }
        mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":null}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.configuration.basic.sampleLimit").value(nullValue()));
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=1",Integer.class)).isNull();
        assertThat(reloads).hasValue(4);
    }

    @Test void enablingFullModeCreatesTheTableAndChangingToSampleModePreservesIt() throws Exception {
        mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":-1}")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FD_1",Long.class)).isZero();
        mvc.perform(get("/api/configurations/1/full-sample-storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.full").value(true)).andExpect(jsonPath("$.tableName").value("TSS_BCOMP_FD_1"))
            .andExpect(jsonPath("$.ready").value(true));
        mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":1}")).andExpect(status().isOk());
        mvc.perform(get("/api/configurations/1/full-sample-storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.full").value(false)).andExpect(jsonPath("$.tableName").value(nullValue()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FD_1",Long.class)).isZero();
    }

    @Test void reportsCommittedFullSettingWhenAnIncompatibleTablePreventsPreparation() throws Exception {
        jdbc.execute("CREATE TABLE TSS_BCOMP_FD_1(unrelated VARCHAR(20))");
        mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":-1}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.saved").value(true)).andExpect(jsonPath("$.warning").isString()).andExpect(jsonPath("$.storageWarning").isString());
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW",Integer.class)).isEqualTo(-1);
        mvc.perform(get("/api/configurations/1/full-sample-storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.ready").value(false)).andExpect(jsonPath("$.message").isString());
    }

    @Test void importPreparesExplicitAndRestoredFullSettingsAfterStableIdResolution() throws Exception {
        String template;
        try(var in=new ClassPathResource("axon-primary-key-hash-config.sql").getInputStream()) {
            template=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        mvc.perform(multipart("/api/configurations/import").file(script(template.replace(",'HASH',37",",'HASH',-1"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(true));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FD_1",Long.class)).isZero();
        jdbc.execute("DROP TABLE TSS_BCOMP_FD_1");
        String omitted=template.replace(",bcomp_sample_limit","").replace(",'HASH',37",",'HASH'").replace("(1,","(9,");
        mvc.perform(multipart("/api/configurations/import").file(script(omitted))).andExpect(status().isOk());
        mvc.perform(get("/api/configurations/1/full-sample-storage")).andExpect(status().isOk())
            .andExpect(jsonPath("$.tableName").value("TSS_BCOMP_FD_1")).andExpect(jsonPath("$.ready").value(true));
    }

    @Test void failedImportPreparationStillReportsTheCommittedConfigurationAndCleanup() throws Exception {
        jdbc.execute("CREATE TABLE TSS_BCOMP_FD_1(unrelated VARCHAR(20))");
        String template;
        try(var in=new ClassPathResource("axon-primary-key-hash-config.sql").getInputStream()) {
            template=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        mvc.perform(multipart("/api/configurations/import").file(script(template.replace(",'HASH',37",",'HASH',-1"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(true))
            .andExpect(jsonPath("$.warning").isString()).andExpect(jsonPath("$.storageWarning").isString()).andExpect(jsonPath("$.cleanup.retentionDays").value(7));
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=1",Integer.class)).isEqualTo(-1);
    }

    @Test void rejectsEveryBodyOutsideTheDedicatedSampleLimitContract() throws Exception {
        for(String body:new String[]{"", "{}", "null", "[]", "{\"limit\":1}", "{\"sampleLimit\":1,\"extra\":0}",
            "{\"sampleLimit\":\"-1\"}", "{\"sampleLimit\":true}", "{\"sampleLimit\":1.0}", "{\"sampleLimit\":1e2}",
            "{\"sampleLimit\":-2}", "{\"sampleLimit\":10001}", "{\"sampleLimit\":99999999999999999999}",
            "{\"sampleLimit\":1,\"sampleLimit\":2}", "{\"sampleLimit\":1} null", "{"}) {
            mvc.perform(put(PATH).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SAMPLE_LIMIT"));
        }
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW",Integer.class)).isEqualTo(37);
        assertThat(reloads).hasValue(0);
    }

    @Test void blocksWaitingAndRunningTasksAndReportsUnknownConfiguration() throws Exception {
        mvc.perform(put("/api/configurations/2/sample-limit").contentType(APPLICATION_JSON).content("{\"sampleLimit\":-1}"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("CONFIGURATION_NOT_FOUND"));
        for(String state:new String[]{"1","2"}) {
            jdbc.update("""
                INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE)
                VALUES(1,'20261130',?,'A',?)
                """,state,state);
            mvc.perform(put(PATH).contentType(APPLICATION_JSON).content("{\"sampleLimit\":-1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFIGURATION_IN_USE"));
            jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='3' WHERE TASK_BATCH=?",state);
        }
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW",Integer.class)).isEqualTo(37);
        assertThat(reloads).hasValue(0);
    }

    @Test void anAggregateUpdateWithoutSampleLimitPreservesDedicatedSetting() throws Exception {
        mvc.perform(put("/api/configurations/1").contentType(APPLICATION_JSON).content("""
            {"basic":{"bcompIndex":1,"name":"acct_master","state":"1"},
             "tableSql":{"origDatabaseId":1,"destDatabaseId":2,"origSql":"select id from old_t","destSql":"select id from new_t"},
             "fields":[{"name":"id","type":"1","oldIndex":1,"newIndex":1,"indexFlag":"1"}]}
            """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.configuration.basic.sampleLimit").value(37));
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW",Integer.class)).isEqualTo(37);
    }

    @Test void restoresOmittedImportLimitByStableIdAndHonorsAnExplicitImportValue() throws Exception {
        String explicit;
        try(var in=new ClassPathResource("axon-primary-key-hash-config.sql").getInputStream()) {
            explicit=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        String omitted=explicit.replace(",bcomp_sample_limit","").replace(",'HASH',37",",'HASH'").replace("(1,","(9,");
        mvc.perform(multipart("/api/configurations/import").file(script(omitted)))
            .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=1",Integer.class)).isEqualTo(37);
        mvc.perform(multipart("/api/configurations/import").file(script(explicit.replace(",'HASH',37",",'HASH',0"))))
            .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=1",Integer.class)).isZero();
    }

    private static MockMultipartFile script(String contents) {
        return new MockMultipartFile("file","axon.sql","application/sql",contents.getBytes(StandardCharsets.UTF_8));
    }
}
