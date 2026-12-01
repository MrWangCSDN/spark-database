package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import cn.sunline.tss.compare.result.FullArchiveCleanup;
import cn.sunline.tss.compare.result.FullArchiveRetention;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ArchiveRetentionTest {
    private static final Clock CLOCK=Clock.fixed(Instant.parse("2026-11-26T02:00:00Z"),ZoneId.of("Asia/Shanghai"));
    private static final String DATE="20200101";
    private static final String OLD="20261119095959";
    private static final String BOUNDARY="20261120000000";
    private static final String RECENT="20261120000001";

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void importExpiresOnlyOldFullVersionsAndCascadesWhilePreservingCurrentRunStatistics(MetadataDbType type) throws Exception {
        var fixture=new Fixture(type);
        fixture.publish("old-current",22,OLD,true);
        fixture.publish("old-replaced",23,"20261119235959",false);
        fixture.publish("new-current",23,RECENT,true);
        fixture.publish("boundary",24,BOUNDARY,true);
        try(var connection=fixture.jdbc.getDataSource().getConnection()) {
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(connection,23);
        }
        fixture.jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1 WHERE BCOMP_INDEX=23");
        fixture.jdbc.update("INSERT INTO TSS_BCOMP_FD_23 SELECT * FROM TSS_BCOMP_FULL_RECORD_NEW WHERE RUN_ID IN ('new-current','old-replaced')");
        fixture.jdbc.update("DELETE FROM TSS_BCOMP_FULL_RECORD_NEW WHERE RUN_ID IN ('new-current','old-replaced')");
        fixture.filter("old-current","new-filter");
        fixture.filter("new-current","keep-filter");
        fixture.jdbc.update("""
            INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE)
            VALUES(22,'20200101','task','A','3')
            """);
        fixture.jdbc.update("""
            INSERT INTO TSS_BCOMP_FULL_RUN_NEW(RUN_ID,BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CREATED_AT)
            VALUES('stage',22,'20200101','task','A','20261118000000')
            """);
        fixture.jdbc.update("INSERT INTO TSS_BCOMP_BATCH_NEW VALUES('batch','request','hash','20200101',NULL,NULL,'20200101000000',1)");

        fixture.importScript().andExpect(status().isOk())
            .andExpect(jsonPath("$.cleanup.cutoff").value("20261119100000"))
            .andExpect(jsonPath("$.cleanup.fullArchiveCutoff").value(BOUNDARY))
            .andExpect(jsonPath("$.cleanup.deletedFullArchives").value(2))
            .andExpect(jsonPath("$.cleanup.deletedFullRecords").value(3));

        assertThat(fixture.jdbc.queryForList("SELECT RUN_ID FROM TSS_BCOMP_FULL_ARCHIVE_NEW ORDER BY RUN_ID",String.class))
            .containsExactly("boundary","new-current");
        assertThat(fixture.jdbc.queryForList("SELECT RUN_ID FROM TSS_BCOMP_FULL_RECORD_NEW ORDER BY RUN_ID",String.class))
            .containsExactly("boundary");
        assertThat(fixture.jdbc.queryForList("SELECT RUN_ID FROM TSS_BCOMP_FD_23",String.class)).containsExactly("new-current");
        for(String table:new String[]{"RUN","DETAIL","HIT","PATTERN"}) {
            assertThat(fixture.jdbc.queryForList("SELECT FILTER_ID FROM TSS_BCOMP_FILTER_"+table+"_NEW",String.class))
                .containsExactly("keep-filter");
        }
        for(String table:new String[]{"TSS_BCOMP_FILTER_RULE_NEW","TSS_BCOMP_FILTER_BIND_NEW","TSS_BCOMP_TASK_NEW",
            "TSS_BCOMP_BATCH_NEW","TSS_BCOMP_FULL_RUN_NEW"}) {
            assertThat(fixture.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class)).isEqualTo(1L);
        }

        fixture.assertDaily("old-current","1",0);
        fixture.assertDaily("new-current","0",1);
        fixture.assertDaily("boundary","0",1);
        fixture.importScript().andExpect(status().isOk()).andExpect(jsonPath("$.cleanup.deletedFullArchives").value(0));
        fixture.assertDaily("old-current","1",0);
    }

    @Test void importStillDeletesExpiredLegacyFullDailyResultsAndTheirFieldStatistics() throws Exception {
        var fixture=new Fixture(MetadataDbType.GAUSSDB);
        fixture.jdbc.update("""
            INSERT INTO TSS_BCOMP_RESULT_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,
                ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,
                DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,DETAILS_EXPIRED)
            VALUES(22,'20200101','legacy-full','20200101','task','A',1,1,0,0,0,1,-1,0,0,0,?,'1')
            """,OLD);
        fixture.jdbc.update("INSERT INTO TSS_BCOMP_FIELD_COUNT_NEW VALUES(22,'20200101','legacy-full','val',1)");
        fixture.jdbc.update("""
            INSERT INTO TSS_BCOMP_FIELD_DIFF_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT)
            VALUES(22,'20200101','legacy-full','pattern','["val"]',1,0)
            """);

        fixture.importScript().andExpect(status().isOk()).andExpect(jsonPath("$.cleanup.deletedResults").value(1))
            .andExpect(jsonPath("$.cleanup.deletedFieldCounts").value(1)).andExpect(jsonPath("$.cleanup.deletedFieldPatterns").value(1));

        for(String table:new String[]{"TSS_BCOMP_RESULT_NEW","TSS_BCOMP_FIELD_COUNT_NEW","TSS_BCOMP_FIELD_DIFF_NEW"}) {
            assertThat(fixture.jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE RUN_ID='legacy-full'",Long.class)).isZero();
        }
    }

    @Test void periodicCleanupExpiresAnArchiveWithoutAnImport() {
        var fixture=new Fixture(MetadataDbType.GAUSSDB);
        fixture.publish("scheduled",22,"20200102000000",true);
        fixture.publish("future",23,"20990102000000",true);

        new FullArchiveRetention(fixture.jdbc.getDataSource()).clean();

        assertThat(fixture.jdbc.queryForList("SELECT RUN_ID FROM TSS_BCOMP_FULL_ARCHIVE_NEW",String.class))
            .containsExactly("future");
        fixture.assertDaily("scheduled","1",0);
        fixture.assertDaily("future","0",1);
    }

    @Test void sharedCleanupRequiresAResourceTransactionAndRespectsCallerRollback() {
        var fixture=new Fixture(MetadataDbType.GAUSSDB);
        fixture.publish("rollback",22,OLD,true);
        fixture.filter("rollback","before");
        assertThatThrownBy(()->FullArchiveCleanup.clean(fixture.jdbc,BOUNDARY)).isInstanceOf(IllegalStateException.class);
        var transaction=new TransactionTemplate(new DataSourceTransactionManager(fixture.jdbc.getDataSource()));
        transaction.executeWithoutResult(status->{
            assertThat(FullArchiveCleanup.clean(fixture.jdbc,BOUNDARY)).isEqualTo(new FullArchiveCleanup.Summary(1,1));
            fixture.assertDaily("rollback","1",0);
            status.setRollbackOnly();
        });
        assertThat(fixture.jdbc.queryForList("SELECT RUN_ID FROM TSS_BCOMP_FULL_RECORD_NEW",String.class)).containsExactly("rollback");
        assertThat(fixture.jdbc.queryForList("SELECT FILTER_ID FROM TSS_BCOMP_FILTER_HIT_NEW",String.class)).containsExactly("before");
        fixture.assertDaily("rollback","0",1);
    }

    private static final class Fixture {
        final JdbcTemplate jdbc;
        final MockMvc mvc;

        Fixture(MetadataDbType type) {
            String mode=type==MetadataDbType.GDB?"MySQL":"PostgreSQL";
            var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+mode+";DB_CLOSE_DELAY=-1","sa","");
            new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
            jdbc=new JdbcTemplate(source);
            jdbc.update("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(1,'old'),(2,'new')");
            jdbc.update("""
                INSERT INTO TSS_BCOMP_FILTER_RULE_NEW(RULE_ID,RULE_NAME,CONDITION_SQL,ACTION_TYPE,TARGET_FIELDS_JSON,ENABLED,VERSION,CREATED_AT,UPDATED_AT)
                VALUES('rule','saved rule','a.val=b.val','ROW','[]','1',1,'20261125000000','20261125000000')
                """);
            jdbc.update("INSERT INTO TSS_BCOMP_FILTER_BIND_NEW(RULE_ID,BCOMP_INDEX) VALUES('rule',22)");
            var repository=new ConfigurationRepository(source,30,MetadataSqlDialect.forType(type),CLOCK);
            mvc=MockMvcBuilders.standaloneSetup(new ConfigurationController(new ConfigurationService(repository,()->{})))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        }

        void publish(String run,long index,String published,boolean current) {
            String columns="""
                (BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,
                 ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,
                 DIFFERENT_SAMPLES,PUBLISHED_AT,FULL_ARCHIVE_VERSION) VALUES(?,?,?,'20200101','task','A',1,1,0,0,0,1,-1,0,0,1,?,1)
                """;
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW"+columns,index,DATE,run,published);
            jdbc.update("""
                INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON)
                VALUES(?,1,'4','["a"]','["b"]','["val"]','{}')
                """,run);
            if(run.equals("old-replaced")) {
                jdbc.update("""
                    INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON)
                    VALUES(?,2,'4','["a"]','["c"]','["val"]','{}')
                    """,run);
            }
            if(current) {
                jdbc.update("INSERT INTO TSS_BCOMP_RESULT_NEW"+columns,index,DATE,run,published);
                jdbc.update("""
                    INSERT INTO TSS_BCOMP_FIELD_DIFF_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT)
                    VALUES(?,?,?,'pattern','["val"]',1,1)
                    """,index,DATE,run);
                jdbc.update("INSERT INTO TSS_BCOMP_FIELD_COUNT_NEW VALUES(?,?,?,'val',1)",index,DATE,run);
            }
        }

        void filter(String archive,String filter) {
            jdbc.update("""
                INSERT INTO TSS_BCOMP_FILTER_RUN_NEW(FILTER_ID,ARCHIVE_RUN_ID,REQUEST_ID,REQUEST_HASH,STATE,CREATED_AT,COMPLETED_AT,RULES_JSON,FIELD_COUNTS_JSON)
                VALUES(?,?,?,'hash','COMPLETE','20261126090000','20261126090000','[]','{}')
                """,filter,archive,filter);
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET LAST_FILTER_ID=? WHERE RUN_ID=?",filter,archive);
            jdbc.update("""
                INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW(FILTER_ID,DIFF_NO,LINE_RESULT,EXCLUDED_FLAG,REMAINING_FIELDS_JSON)
                VALUES(?,1,'4','1','[]')
                """,filter);
            jdbc.update("INSERT INTO TSS_BCOMP_FILTER_HIT_NEW(FILTER_ID,DIFF_NO,RULE_ID,FIELDS_JSON) VALUES(?,1,'rule','[]')",filter);
            jdbc.update("""
                INSERT INTO TSS_BCOMP_FILTER_PATTERN_NEW(FILTER_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT)
                VALUES(?,'pattern','["val"]',1)
                """,filter);
        }

        void assertDaily(String run,String expired,long samples) {
            assertThat(jdbc.queryForObject("SELECT DETAILS_EXPIRED FROM TSS_BCOMP_RESULT_NEW WHERE RUN_ID=?",String.class,run)).isEqualTo(expired);
            assertThat(jdbc.queryForObject("SELECT DIFFERENT_SAMPLES FROM TSS_BCOMP_RESULT_NEW WHERE RUN_ID=?",Long.class,run)).isEqualTo(samples);
            assertThat(jdbc.queryForObject("SELECT DIFFERENT_COUNT FROM TSS_BCOMP_RESULT_NEW WHERE RUN_ID=?",Long.class,run)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_COUNT_NEW WHERE RUN_ID=?",Long.class,run)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT SAMPLE_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE RUN_ID=?",Long.class,run)).isEqualTo(samples);
            assertThat(jdbc.queryForObject("SELECT DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE RUN_ID=?",Long.class,run)).isEqualTo(1L);
        }

        ResultActions importScript() throws Exception {
            try(var input=new ClassPathResource("axon-primary-key-hash-config.sql").getInputStream()) {
                return mvc.perform(multipart("/api/configurations/import")
                    .file(new MockMultipartFile("file","axon.sql","application/sql",input.readAllBytes())));
            }
        }
    }
}
