package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import cn.sunline.tss.compare.task.TaskManagementRepository;
import cn.sunline.tss.compare.task.TaskManagementService;
import cn.sunline.tss.compare.task.TaskController;
import cn.sunline.tss.compare.api.ApiExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UnifiedDifferenceRetentionTest {
    private static final Clock CLOCK=Clock.fixed(Instant.parse("2026-12-02T02:00:00Z"),ZoneId.of("Asia/Shanghai"));
    private static final String CUTOFF="20261126000000";
    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;
    private DailyResultRepository repository;
    private MetadataSqlDialect dialect;

    @BeforeEach void setup() {fixture(MetadataDbType.GAUSSDB);}
    private void fixture(MetadataDbType type) {
        source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(type==MetadataDbType.GDB?"MySQL":"PostgreSQL")+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc=new JdbcTemplate(source);dialect=MetadataSqlDialect.forType(type);
        repository=new DailyResultRepository(source,new ObjectMapper(),dialect,CLOCK);
    }

    @ParameterizedTest
    @CsvSource({"2026-12-01T15:59:59Z,Asia/Shanghai,20261125000000",
        "2026-12-01T16:00:00Z,Asia/Shanghai,20261126000000",
        "2024-03-01T00:00:00Z,UTC,20240224000000",
        "2027-01-01T00:00:00Z,UTC,20261226000000",
        "2026-12-01T16:00:00Z,UTC,20261125000000"})
    void fixedNaturalDayWindowRespectsMidnightLeapYearAndServiceZone(String instant,String zone,String expected) {
        Clock clock=Clock.fixed(Instant.parse(instant),ZoneId.of(zone));
        assertThat(DifferenceRetention.cutoff(clock)).isEqualTo(expected);
        assertThat(FullArchiveCleanup.cutoff(clock)).isEqualTo(expected);
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void readsAndScheduledCleanupUseTheSamePublicationBoundaryAndPreserveStatistics(MetadataDbType type) {
        fixture(type);
        publication(1,"20261125235959");publication(2,CUTOFF);publication(3,"20261126000001");
        assertThat(repository.exact(1,"20000101").detailsExpired()).isEqualTo("1");
        assertThat(repository.exact(2,"20000101").detailsExpired()).isEqualTo("0");
        assertThat(repository.exact(3,"20000101").differentSamples()).isEqualTo(1);
        assertThat(repository.samples(1,"20000101","4","run1",null,0,20).items()).isEmpty();
        assertThat(repository.fieldPatterns(1,"20000101","run1").get(0).sampleCount()).isZero();
        assertThat(repository.exportSnapshot("20000101").results()).hasSize(3)
            .allSatisfy(row->assertThat(row.fieldCounts()).containsEntry("val",1L));
        new ResultRetention(repository,CLOCK).clean();
        assertThat(jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_DTL_NEW ORDER BY BCOMP_INDEX",Long.class)).containsExactly(2L,3L);
        assertThat(jdbc.queryForObject("SELECT DETAILS_EXPIRED FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=1",String.class)).isEqualTo("1");
        for(String table:new String[]{"RESULT","FIELD_COUNT","FIELD_DIFF"})
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_"+table+"_NEW",Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE BCOMP_INDEX=1",Long.class)).isEqualTo(1);
    }

    @Test void legacySettingsIncludingInvalidValuesCannotChangeTheWindowOrBreakStartup() {
        publication(1,"20000101000000");
        try(var context=new AnnotationConfigApplicationContext()) {
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,"compare.result.retention-days=invalid","BD_DIFF_RETENTION_DAYS=30");
            context.registerBean(DailyResultRepository.class,()->repository);
            context.register(ResultRetention.class);
            assertThatCode(context::refresh).doesNotThrowAnyException();
            context.getBean(ResultRetention.class).clean();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW",Long.class)).isZero();
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void scheduledLegacyCleanupAndTaskReadsShareReliableIdentityProtection(MetadataDbType type) throws Exception {
        fixture(type);
        String[] states={"3","4","5","3","3","3","2","3"};
        String[] ends={"20261125235959","20261125235959","20261125235959",CUTOFF,"20260230000000",null,"20000101000000","20261125235959"};
        for(int i=0;i<states.length;i++)legacy(10+i,states[i],ends[i]);
        jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(17,'20990101','legacy','OTHER','3','20261126000000')");
        jdbc.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_RESULT) VALUES(18,'20990101','legacy','orphan','4')");
        MockMvc mvc=tasks();
        mvc.perform(get("/api/tasks/10/20990101/legacy/D/differences")).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/tasks/17/20990101/legacy/D/differences")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/tasks/14/20990101/legacy/D/differences")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        new ResultRetention(repository,CLOCK).clean();
        assertThat(jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_DTL_NEW ORDER BY BCOMP_INDEX",Long.class)).containsExactly(13L,14L,15L,16L,17L,18L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW",Long.class)).isEqualTo(9);
        mvc.perform(get("/api/tasks/10/20990101/legacy/D/database-context")).andExpect(status().isOk());
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void oldTaskRouteUsesModernPublicationRatherThanTaskAgeAndKeepsFilteringPaging(MetadataDbType type) throws Exception {
        fixture(type);
        publication(1,"20261125235959");publication(2,CUTOFF);publication(3,"20261126000001");
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAILS_EXPIRED='1' WHERE BCOMP_INDEX=3");
        for(int id=1;id<=3;id++)jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(?,'20990101','modern','D','3','20000101000000')",id);
        MockMvc mvc=tasks();
        mvc.perform(get("/api/tasks/1/20990101/modern/D/differences")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/tasks/2/20990101/modern/D/differences").param("lineResult","4").param("businessKey","key2").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].businessKey").value("key2"));
        mvc.perform(get("/api/tasks/2/20990101/modern/D/differences").param("page","1").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/tasks/3/20990101/modern/D/differences")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test void legacyFailureDoesNotPreventOrdinaryScheduledExpiry() {
        publication(1,"20261125235959");
        // A missing task table prevents legacy age inspection; modern expiry does not depend on it.
        jdbc.execute("DROP TABLE TSS_BCOMP_TASK_NEW");
        new ResultRetention(repository,CLOCK).clean();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW",Long.class)).isZero();
    }

    @Test void legacyCleanupRollsBackWithItsCaller() {
        legacy(10,"3","20261125235959");
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(status->{assertThat(LegacyDifferenceRetention.clean(jdbc,CUTOFF)).isEqualTo(1);status.setRollbackOnly();});
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW",Long.class)).isEqualTo(1);
    }

    private MockMvc tasks() {
        var taskRepository=new TaskManagementRepository(source,30,dialect,CLOCK);
        return MockMvcBuilders.standaloneSetup(new TaskController(new TaskManagementService(taskRepository,null)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }
    private void publication(int id,String published) {
        jdbc.update("""
            INSERT INTO TSS_BCOMP_RESULT_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,
              ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,
              DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,FIELD_COUNTS_VERSION,FIELD_COUNTS_SIZE)
            VALUES(?,'20000101',?,'20990101','modern','D',1,1,0,0,0,1,100,0,0,1,?,1,1)
            """,id,"run"+id,published);
        jdbc.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,RESULT_DATE,LINE_RESULT,SAMPLE_NO,COMP_INDEX_STR,DETAIL_JSON) VALUES(?,'20990101','modern','20000101','4',1,?,'{}')",id,"key"+id);
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_DIFF_NEW VALUES(?,'20000101',?,'pattern','[\"val\"]',1,1,1)",id,"run"+id);
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_COUNT_NEW VALUES(?,'20000101',?,'val',1)",id,"run"+id);
    }
    private void legacy(int id,String state,String end) {
        jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(?,'20990101','legacy','D',?,?)",id,state,end);
        jdbc.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_RESULT) VALUES(?,'20990101','legacy','key','4')",id);
    }
}
