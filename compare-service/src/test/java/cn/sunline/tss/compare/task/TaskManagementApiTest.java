package cn.sunline.tss.compare.task;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TaskManagementApiTest {
    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        var repository = new TaskManagementRepository(source, 30);
        var service = new TaskManagementService(repository, null);
        mvc = MockMvcBuilders.standaloneSetup(new TaskController(service), new DashboardController(service))
            .setControllerAdvice(new ApiExceptionHandler()).build();

        jdbc.update("insert into TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_TYPE,BCOMP_DATE_MODE,BCOMP_TIME_NODE,BCOMP_STATE) values(22,'客户余额核对','2','2','EOD','1')");
        jdbc.update("insert into TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION) values(1,'old','jdbc:old','u','p','D','0'),(2,'new','jdbc:new','u','p','D','0')");
        jdbc.update("insert into TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL) values(22,1,2,'OLD_SQL','NEW_SQL')");
        jdbc.update("insert into TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_PARTITION_FLAG,FIELD_IGNORE_FLAG) values(22,'ID','1',1,1,'1','1','0')");
    }

    @Test
    void preservesBatchTaskNameAndDetailsAfterConfigurationReplacement() throws Exception {
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isCreated());
        String batch = jdbc.queryForObject("select TASK_BATCH from TSS_BCOMP_TASK_NEW", String.class);
        jdbc.update("insert into TSS_BCOMP_BATCH_NEW values(?, 'history-request', 'hash', '20260920', '20260919', null, '20260920120000', 1)", batch);
        jdbc.update("insert into TSS_BCOMP_BATCH_ITEM_NEW values(?,22,'历史配置名称','CORE','EOD','20260919','hash')", batch);
        jdbc.update("delete from TSS_BCOMP_CONF_NEW");

        mvc.perform(get("/api/tasks")).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].configurationName").value("历史配置名称"));
        mvc.perform(get("/api/tasks/22/20260920/" + batch + "/EOD"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.configurationName").value("历史配置名称"));
        mvc.perform(get("/api/tasks").param("keyword", "历史配置"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/dashboard")).andExpect(status().isOk())
            .andExpect(jsonPath("$.recentTasks[0].configurationName").value("历史配置名称"));
    }

    @Test
    void retainsLegacyTaskWithoutBatchSnapshotAfterConfigurationDeletion() throws Exception {
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isCreated());
        jdbc.update("delete from TSS_BCOMP_CONF_NEW");
        mvc.perform(get("/api/tasks")).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].configurationName").value("22"));
    }

    @Test
    void createsWaitingTaskUsingOriginalColumns() throws Exception {
        String request = """
            {"bcompIndex":22,"taskBusinessDate":"20260920","verifyBusinessDate":"20260919","taskBatch":"001","timeNode":"EOD"}
            """;
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(request))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.configurationName").value("客户余额核对"))
            .andExpect(jsonPath("$.taskState").value("1"));

        var row = jdbc.queryForMap("select * from TSS_BCOMP_TASK_NEW");
        assertThat(row.get("TASK_STATE")).isEqualTo("1");
        assertThat(row.get("TASK_RESULT")).isNull();
        assertThat(row.get("CREATE_DATETIME").toString()).hasSize(14);
    }

    @Test
    void rejectsTaskWhenEitherCompatibleConnectionHasNoCurrentSchema() throws Exception {
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:postgresql://old/core',DATABASE_DRIVER='org.postgresql.Driver' where DATABASE_ID=1");
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:postgresql://new/core?currentSchema=business',DATABASE_DRIVER='org.postgresql.Driver' where DATABASE_ID=2");

        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("CURRENT_SCHEMA_REQUIRED"));

        assertThat(jdbc.queryForObject("select count(*) from TSS_BCOMP_TASK_NEW", Integer.class)).isZero();
    }

    @Test
    void createsTaskWhenBothCompatibleConnectionsSpecifyCurrentSchema() throws Exception {
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:postgresql://old/core?ssl=true&currentSchema=business',DATABASE_DRIVER='org.postgresql.Driver' where DATABASE_ID=1");
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:opengauss://new/core?CURRENTSCHEMA=business',DATABASE_DRIVER='org.opengauss.Driver' where DATABASE_ID=2");

        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isCreated());
    }

    @Test
    void createsTaskForOracleAndMysqlConnectionsWithoutCurrentSchema() throws Exception {
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:oracle:thin:@old:1521/core',DATABASE_DRIVER='oracle.jdbc.OracleDriver' where DATABASE_ID=1");
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:mysql://new/core',DATABASE_DRIVER='com.mysql.cj.jdbc.Driver' where DATABASE_ID=2");

        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isCreated());
    }

    @Test
    void rejectsDuplicateThreePartIdentityEvenWithAnotherTimeNode() throws Exception {
        jdbc.update("insert into TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) values(22,'20260920','001','AM','1')");
        String request = """
            {"bcompIndex":22,"taskBusinessDate":"20260920","verifyBusinessDate":"20260919","taskBatch":"001","timeNode":"EOD"}
            """;
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(request))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TASK_IDENTITY_CONFLICT"));
    }

    @Test
    void rejectsConfigurationWithoutBusinessKey() throws Exception {
        jdbc.update("update TSS_BCOMP_FIELD_NEW set FIELD_INDEX_FLAG='0'");
        String request = """
            {"bcompIndex":22,"taskBusinessDate":"20260920","verifyBusinessDate":"20260919","taskBatch":"001","timeNode":"EOD"}
            """;
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(request))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("CONFIGURATION_INCOMPLETE"));
    }

    @Test
    void listsAndLooksUpExactTaskAndPagesDifferences() throws Exception {
        jdbc.update("insert into TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,CREATE_DATETIME,TASK_STATE,TASK_RESULT,FILE1_ACOUNT,FILE2_ACOUNT) values(22,'20260920','001','EOD','20260920160000','3','1',3,3)");
        jdbc.update("insert into TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_CONTENT1,LINE_CONTENT2,LINE_RESULT,FDTL_REASON) values(22,'20260920','001','[A]','A|+|old','A|+|new','4','VAL')");
        jdbc.update("insert into TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_CONTENT1,LINE_CONTENT2,LINE_RESULT,FDTL_REASON) values(22,'20260920','001','[B]','', 'B|+|new','2','')");

        mvc.perform(get("/api/tasks").param("size", "20").param("sort", "createdAt,desc"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].taskResult").value("1"));
        mvc.perform(get("/api/tasks/22/20260920/001/EOD"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.file1Count").value(3));
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/differences").param("lineResult", "4"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].businessKey").value("[A]"));
    }
    @Test void oldTaskRouteHidesReliablyExpiredLegacyDetailsWithoutDeletingTheTask() throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(22,'20990101','old','D','3','20000101000000')");
        jdbc.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_RESULT,LINE_CONTENT1) VALUES(22,'20990101','old','secret','4','old value')");
        mvc.perform(get("/api/tasks/22/20990101/old/D/differences")).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/tasks/22/20990101/old/D")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW",Long.class)).isEqualTo(1);
    }

    @Test
    void rejectsOversizedPageAndSortInjection() throws Exception {
        mvc.perform(get("/api/tasks").param("size", "101"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAGE"));
        mvc.perform(get("/api/tasks").param("sort", "TASK_STATE;drop table TSS_BCOMP_TASK_NEW"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_SORT"));
    }

    @Test
    void dashboardUsesBoundedRecentTaskQuery() throws Exception {
        jdbc.update("insert into TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,CREATE_DATETIME,TASK_STATE) values(22,'20260920','001','EOD','20260920160000','2')");
        mvc.perform(get("/api/dashboard"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.runningCount").value(1))
            .andExpect(jsonPath("$.recentTasks.length()").value(1));
    }

    @Test
    void resolvesDatabaseNamesFromActualSqlReferencesWithoutCredentials() throws Exception {
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest()))
            .andExpect(status().isCreated());
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_NAME='sit' where DATABASE_ID=1");
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_NAME='uat' where DATABASE_ID=2");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set ORIG_DATABASE_ID=2,DEST_DATABASE_ID=1");
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/database-context"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.originDatabaseId").value(2))
            .andExpect(jsonPath("$.originDatabaseName").value("uat"))
            .andExpect(jsonPath("$.destinationDatabaseId").value(1))
            .andExpect(jsonPath("$.destinationDatabaseName").value("sit"))
            .andExpect(jsonPath("$.contextSource").value("CONFIGURATION_FALLBACK"))
            .andExpect(jsonPath("$.length()").value(5));
        jdbc.update("delete from TSS_BCOMP_DATABASE_CONFIG_NEW where DATABASE_ID=2");
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/database-context"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.originDatabaseId").value(2))
            .andExpect(jsonPath("$.originDatabaseName").isEmpty());
        jdbc.update("delete from TSS_BCOMP_TABLE_SQL_NEW");
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/database-context"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.originDatabaseId").isEmpty());
        mvc.perform(get("/api/tasks/22/20260920/001/OTHER/database-context"))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
    }

    @Test void taskConnectionContextUsesItsFullIdentityAndFrozenNames() throws Exception {
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest())).andExpect(status().isCreated());
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest().replace("001","002"))).andExpect(status().isCreated());
        jdbc.update("update TSS_BCOMP_TASK_NEW set ORIGIN_DATABASE_ID=3,ORIGIN_DATABASE_NAME='SIT snapshot',DESTINATION_DATABASE_ID=4,DESTINATION_DATABASE_NAME='UAT snapshot' where TASK_BATCH='001'");
        jdbc.update("update TSS_BCOMP_TASK_NEW set ORIGIN_DATABASE_ID=9,ORIGIN_DATABASE_NAME='Other origin',DESTINATION_DATABASE_ID=10,DESTINATION_DATABASE_NAME='Other destination' where TASK_BATCH='002'");
        jdbc.update("delete from TSS_BCOMP_TABLE_SQL_NEW");
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/database-context")).andExpect(status().isOk())
            .andExpect(jsonPath("$.originDatabaseId").value(3)).andExpect(jsonPath("$.originDatabaseName").value("SIT snapshot"))
            .andExpect(jsonPath("$.destinationDatabaseId").value(4)).andExpect(jsonPath("$.destinationDatabaseName").value("UAT snapshot"))
            .andExpect(jsonPath("$.contextSource").value("TASK_SNAPSHOT")).andExpect(jsonPath("$.length()").value(5));
        mvc.perform(get("/api/tasks/22/20260920/002/EOD/database-context")).andExpect(status().isOk())
            .andExpect(jsonPath("$.originDatabaseId").value(9)).andExpect(jsonPath("$.destinationDatabaseId").value(10));
    }

    @Test void incompleteTaskConnectionContextIsRejectedInsteadOfCombiningWithDefaults() throws Exception {
        mvc.perform(post("/api/tasks").contentType(APPLICATION_JSON).content(taskRequest())).andExpect(status().isCreated());
        jdbc.update("update TSS_BCOMP_TASK_NEW set ORIGIN_DATABASE_ID=3 where TASK_BATCH='001'");
        mvc.perform(get("/api/tasks/22/20260920/001/EOD/database-context")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TASK_DATABASE_CONTEXT_INVALID"));
    }

    private static String taskRequest() {
        return """
            {"bcompIndex":22,"taskBusinessDate":"20260920","verifyBusinessDate":"20260919","taskBatch":"001","timeNode":"EOD"}
            """;
    }
}
