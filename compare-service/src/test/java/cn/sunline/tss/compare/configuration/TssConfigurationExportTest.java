package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TssConfigurationExportTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MockMvc mvc;
    private JdbcTemplate origin;
    private JdbcTemplate target;
    private static final String SQL = "select id,note from acct";

    private JdbcTemplate business(long id) {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc.update("""
            INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW
                (DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION)
            VALUES(?, 'test', ?, 'sa', '', 'org.h2.Driver', '0')
            """,id,db.getUrl());
        var connection = new JdbcTemplate(db);
        connection.execute("create table acct(id int primary key, note varchar(128) not null,tag varchar(20))");
        connection.execute("create table bill_2(id int primary key)");
        return connection;
    }

    private void save(long index, String orig, String dest) {
        jdbc.update("""
            INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_NAME,BCOMP_STATE,SOURCE_TABLE_NAME,
                CONFIGURATION_NAME,BCOMP_MODULE,REVISER_NAME,REVISER_USERNAME)
            VALUES(?,'2',?,'1','acct',?,'dept','李明','li')
            """,index,"acct_"+index,"账户 "+index);
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL) VALUES(?,1,2,?,?)",
            index,orig,dest);
        jdbc.update("""
            INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG)
            VALUES(?,'id','1',1,1,'1'),(?,'note','1',2,2,'0')
            """,index,index);
    }

    private JsonNode failed(int total, String... codes) throws Exception {
        var response = mvc.perform(get("/api/configurations/export-tss"))
            .andExpect(status().isUnprocessableEntity()).andExpect(header().doesNotExist("Content-Disposition"))
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.total").value(total)).andExpect(jsonPath("$.traceId").isNotEmpty())
            .andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(body.path("issues")).hasSize(codes.length);
        for (int i=0; i<codes.length; i++) {
            assertThat(body.at("/issues/"+i+"/code").asText()).as(body.toString()).isEqualTo(codes[i]);
        }
        assertThat(body.toString()).doesNotContain("jdbc:", "org.h2", "AS bd_tss_config", "ORIG_SQL", "origSql",
            "databasePassword", "SELECT * FROM", "supersecret");
        return body;
    }

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        origin = business(1);
        target = business(2);
        var exporter = new TssConfigurationExporter(source, 30, 357);
        mvc = MockMvcBuilders.standaloneSetup(new TssConfigurationExportController(exporter))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void downloadsSavedTypeTwoConfigurationsInOrderWithBothSidesAndTableSuffixes() throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_NAME,SOURCE_TABLE_NAME,CONFIGURATION_NAME,BCOMP_SAMPLE_LIMIT) "
            + "VALUES(200,'2','acct_1','acct','中文配置',-1),(77,'2','acct',NULL,NULL,NULL),"
            + "(155,'2','bill_2',NULL,NULL,NULL),(9,'1','other-type',NULL,NULL,NULL)");
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_STATE='1'");
        target.execute("create schema ccbs_base");
        target.execute("create table ccbs_base.acct(id int primary key, note varchar(128))");
        String orig = "(SELECT ID, '甲''乙' AS NOTE\nFROM acct WHERE tag = 'a-b') orig";
        String dest = "(SELECT NOTE, ID FROM ccbs_base.acct) dest";
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_SQL,DEST_SQL) VALUES(77,?,?),(155,?,?),(200,?,?)",
            "select id from acct", "select id from acct", "bill_2", "bill_2", orig, dest);
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_DATABASE_ID=1, DEST_DATABASE_ID=2");
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_MEMO,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG) "
            + "VALUES(77,'ID','1','主键',NULL,NULL,'1'),(155,'ID','1','主键',1,1,'1'),"
            + "(200,'NOTE','2','备注',2,1,'0'),(200,'ID','1','主键',1,2,'1')");
        String body = download();
        assertThat(download()).isEqualTo(body);
        var lines = body.lines().toList();
        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).isEqualTo("-- BD TSS BACKFILL V1");
        var base = record(lines.get(1));
        assertThat(base.path("sourceTableName").asText()).isEqualTo("acct");
        assertThat(base.path("fields").get(0).get("oldIndex").isNull()).isTrue();
        assertThat(base.path("fields").get(0).get("newIndex").isNull()).isTrue();
        assertThat(base.path("partitionNum").asInt()).isEqualTo(1);
        assertThat(base.path("sampleLimit").asInt()).isEqualTo(357);
        assertThat(base.path("maxPartitionNum").asInt()).isEqualTo(64);
        assertThat(record(lines.get(2)).path("sourceTableName").asText()).isEqualTo("bill_2");
        var extra = record(lines.get(3));
        assertThat(extra.path("sourceTableName").asText()).isEqualTo("acct");
        assertThat(extra.path("comparisonCode").asText()).isEqualTo("acct_1");
        assertThat(extra.path("configurationName").asText()).isEqualTo("中文配置");
        assertThat(extra.path("sampleLimit").asInt()).isEqualTo(-1);
        assertThat(extra.path("origSql").asText()).isEqualTo(orig);
        assertThat(extra.path("destSql").asText()).isEqualTo(dest);
        assertThat(extra.path("fields")).isEqualTo(json.readTree("""
            [{"name":"ID","type":"1","memo":"主键","oldIndex":1,"newIndex":2,"key":true},
             {"name":"NOTE","type":"2","memo":"备注","oldIndex":2,"newIndex":1,"key":false}]
            """));
        assertThat(extra.size()).isEqualTo(9);
    }

    @Test void reportsIncompleteConfigurationInsteadOfReturningPartialScript() throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_NAME) VALUES(155,'2','acct')");
        mvc.perform(get("/api/configurations/export-tss")).andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.code").value("INCOMPLETE_TSS_CONFIGURATION"));
    }

    @Test void returnsAllOffendingConfigurationsInOrderAndOnlyDownloadsAfterCorrections() throws Exception {
        save(40, SQL, "select id,note from acct where missing_in_target=1");
        save(10, "delete from acct", SQL);
        save(30, SQL, "select id,tag from acct");
        save(20, SQL, SQL);
        save(50, SQL, "select id,note from other");
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_NAME) VALUES(70,'2','no_sql'),(80,'1','ignored')");
        var report = failed(6, "INVALID_CONFIGURATION_SQL","SQL_FIELDS_MISMATCH","SQL_FIELD_NOT_FOUND",
            "SQL_MAIN_TABLE_MISMATCH","INCOMPLETE_TSS_CONFIGURATION");
        assertThat(report.path("code").asText()).isEqualTo("TSS_CONFIGURATION_VALIDATION_FAILED");
        var issue = report.at("/issues/2");
        assertThat(issue.path("bcompIndex").asLong()).isEqualTo(40);
        assertThat(issue.path("comparisonCode").asText()).isEqualTo("acct_40");
        assertThat(issue.path("sourceTableName").asText()).isEqualTo("acct");
        assertThat(issue.path("configurationName").asText()).isEqualTo("账户 40");
        assertThat(issue.path("module").asText()).isEqualTo("dept");
        assertThat(issue.path("reviserName").asText()).isEqualTo("李明");
        assertThat(issue.path("reviserUsername").asText()).isEqualTo("li");
        assertThat(issue.path("message").asText()).contains("目标 SQL EXPLAIN", "MISSING_IN_TARGET");
        assertThat(jdbc.queryForObject("select orig_sql from TSS_BCOMP_TABLE_SQL_NEW where bcomp_index=10",String.class))
            .isEqualTo("delete from acct");
        jdbc.update("delete from TSS_BCOMP_CONF_NEW where bcomp_index=70");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set orig_sql=?,dest_sql=?",SQL,SQL);
        assertThat(download().lines()).hasSize(6);
    }

    @Test void refusesUncoveredKeysWrongSelectionsAndStaleFieldRulesWithoutAutoRepair() throws Exception {
        origin.execute("create index ix_note on acct(note)");
        save(1,"select note from acct","select note from acct");
        for (int i=2;i<=7;i++) save(i,SQL,SQL);
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_index_flag=case field_name when 'id' then '0' else '1' end where bcomp_index=2");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_index_flag='0' where bcomp_index=3");
        jdbc.update("delete from TSS_BCOMP_FIELD_NEW where bcomp_index=4 and field_name='note'");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_name='stale' where bcomp_index=5 and field_name='note'");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_type='9' where bcomp_index=6 and field_name='note'");
        jdbc.update("update TSS_BCOMP_CONF_NEW set source_table_name='unexpected' where bcomp_index=7");
        var report=failed(7,"SQL_KEY_NOT_COVERED","INVALID_BUSINESS_KEY","BUSINESS_KEY_REQUIRED",
            "SQL_FIELD_RULES_MISMATCH","SQL_FIELD_RULES_MISMATCH","INVALID_FIELD","SQL_SOURCE_TABLE_MISMATCH");
        assertThat(report.at("/issues/3/message").asText()).containsIgnoringCase("note");
        assertThat(report.at("/issues/4/message").asText()).containsIgnoringCase("stale");
        assertThat(jdbc.queryForObject("select count(*) from TSS_BCOMP_FIELD_NEW where bcomp_index=3 and field_index_flag='1'",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from TSS_BCOMP_FIELD_NEW where bcomp_index=4",Integer.class)).isOne();
    }

    @Test void checksStoredUniqueKeyAndAliasesAgainstLiveIndexesAndBothDatabases() throws Exception {
        origin.execute("create unique index ux_note on acct(note)");
        save(7,"select id,tag as note from acct","select note, id from acct");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_index_flag=case field_name when 'id' then '0' else '1' end");
        assertThat(download()).contains("BD TSS BACKFILL V1");
        origin.execute("drop index ux_note");
        failed(1,"INVALID_BUSINESS_KEY");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_index_flag=case field_name when 'id' then '1' else '0' end");
        origin.execute("alter table acct drop column tag");
        assertThat(failed(1,"SQL_FIELD_NOT_FOUND").at("/issues/0/message").asText()).contains("源 SQL EXPLAIN");
    }

    @Test void rejectsIncompleteCompositeKeyAndBadPhysicalMappings() throws Exception {
        origin.execute("alter table acct drop primary key");
        origin.execute("alter table acct add primary key(id,note)");
        for(int i=1;i<=3;i++) save(i,SQL,SQL);
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_index_flag='1' where bcomp_index>1");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set RECORD_QUERY_CONFIG=? where bcomp_index=2",
            "{\"origin\":{\"table\":\"acct\",\"keys\":{\"id\":\"id\"}}}");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set RECORD_QUERY_CONFIG='malformed' where bcomp_index=3");
        failed(3,"INVALID_BUSINESS_KEY","INVALID_RECORD_QUERY_MAPPING","INVALID_RECORD_QUERY_MAPPING");
    }

    @Test void includesOnlyKnownColumnIdentifiersOrSafeReasonsInSharedDiagnostics() {
        var denied = new SQLException("SELECT command denied to user 'private_login'@'private_host'", "42501");
        assertThat(ConfigurationSqlInspector.reportReason(denied,false))
            .contains("权限").doesNotContain("private_login","private_host");
        var unknown = new SQLException("ERROR: column \"missing_amt\" does not exist\ninput 'private_value'", "42703");
        assertThat(ConfigurationSqlInspector.reportReason(unknown,true)).contains("missing_amt").doesNotContain("private_value");
        var unrecognized = new SQLException("ERROR: column \"odd name=private_value\" does not exist", "42703");
        assertThat(ConfigurationSqlInspector.reportReason(unrecognized,true)).doesNotContain("private_value");
    }

    @Test void unavailableOrMissingConnectionIsReportedForEveryAffectedConfiguration() throws Exception {
        for(int i=1;i<=3;i++) save(i,SQL,SQL);
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set dest_database_id=99 where bcomp_index=2");
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set database_driver='invalid.class', database_password='supersecret' where database_id=2");
        var result=failed(3,"SQL_DATABASE_UNAVAILABLE","INVALID_CONFIGURATION","SQL_DATABASE_UNAVAILABLE");
        assertThat(result.at("/issues/0/message").asText()).contains("目标");
        assertThat(result.toString()).doesNotContain("invalid.class");
    }

    @Test void namesOnlyTheMissingPiecesAndDoesNotExposeAPartialFile() throws Exception {
        save(10,SQL," ");
        save(11,"",SQL);
        save(12,SQL,SQL);
        jdbc.update("delete from TSS_BCOMP_FIELD_NEW where bcomp_index=12");
        var report=failed(3,"INCOMPLETE_TSS_CONFIGURATION","INCOMPLETE_TSS_CONFIGURATION","INCOMPLETE_TSS_CONFIGURATION");
        assertThat(report.at("/issues/0/message").asText()).contains("目标 SQL").doesNotContain("源 SQL","字段规则");
        assertThat(report.at("/issues/1/message").asText()).contains("源 SQL").doesNotContain("目标 SQL","字段规则");
        assertThat(report.at("/issues/2/message").asText()).contains("字段规则").doesNotContain("SQL");
    }

    @Test void enforcesActualPositionsOnlyInPositionalMode() throws Exception {
        save(1, SQL, "select note,id from acct");
        save(2, SQL, SQL);
        jdbc.update("update TSS_BCOMP_FIELD_NEW set FIELD_NEW_INDEX=null where BCOMP_INDEX=2");
        assertThat(download().lines()).hasSize(3);
        mvc = MockMvcBuilders.standaloneSetup(new TssConfigurationExportController(
            new TssConfigurationExporter(jdbc.getDataSource(),30,357,false)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
        failed(2,"SQL_FIELD_RULES_MISMATCH","INVALID_FIELD");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set FIELD_NEW_INDEX=case BCOMP_INDEX when 1 then 3-FIELD_OLD_INDEX else FIELD_OLD_INDEX end");
        assertThat(download().lines()).hasSize(3);
    }

    @Test void validatesAnExplicitDefaultTableAndKeepsHistoricalSuffixes() throws Exception {
        save(1, SQL, SQL);
        save(2, SQL, SQL);
        jdbc.update("update TSS_BCOMP_CONF_NEW set SOURCE_TABLE_NAME=BCOMP_NAME where BCOMP_INDEX=1");
        jdbc.update("update TSS_BCOMP_CONF_NEW set SOURCE_TABLE_NAME='different', BCOMP_NAME='different' where BCOMP_INDEX=2");
        assertThat(failed(2,"SQL_SOURCE_TABLE_MISMATCH").at("/issues/0/bcompIndex").asLong()).isEqualTo(2);
    }

    @Test void opensAnIncompleteRowForRepairAndExportsItOnceSaved() throws Exception {
        save(8, SQL, SQL);
        jdbc.update("delete from TSS_BCOMP_TABLE_SQL_NEW where bcomp_index=8");
        failed(1,"INCOMPLETE_TSS_CONFIGURATION");
        var service=new ConfigurationService(new ConfigurationRepository(jdbc.getDataSource(),30),()->{},1024,true);
        var current=service.find(8);
        assertThat(current.tableSql().origSql()).isEmpty();
        assertThat(current.tableSql().destSql()).isEmpty();
        var result=service.update(8,new ConfigurationCommand(current.basic(),new TableSqlConfiguration(1,2,SQL,SQL),current.fields()));
        assertThat(result.saved()).isTrue();
        assertThat(download().lines()).hasSize(2);
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set orig_sql=null where bcomp_index=8");
        assertThat(service.find(8).tableSql().origSql()).isEmpty();
    }

    @Test void repairsMissingOrUnparseableSqlForASuffixedCodeWithoutAllowingAChangeOfPhysicalTable() throws Exception {
        var service=new ConfigurationService(new ConfigurationRepository(jdbc.getDataSource(),30),()->{},1024,true);
        save(1,SQL,SQL);
        save(2,"not a select",SQL);
        save(3,"select id from bill_2","select id from bill_2");
        jdbc.update("delete from TSS_BCOMP_TABLE_SQL_NEW where bcomp_index=1");
        jdbc.update("update TSS_BCOMP_CONF_NEW set source_table_name=bcomp_name");
        failed(3,"INCOMPLETE_TSS_CONFIGURATION","INVALID_CONFIGURATION_SQL","SQL_SOURCE_TABLE_MISMATCH");
        for (long index : List.of(1L,2L,3L)) {
            var current=service.find(index);
            var next=new ConfigurationCommand(current.basic(),new TableSqlConfiguration(1,2,SQL,SQL),current.fields());
            if (index==3) {
                assertThatThrownBy(() -> service.update(index,next)).hasMessageContaining("真实表");
                continue;
            }
            var other=new ConfigurationCommand(current.basic(),new TableSqlConfiguration(1,2,"bill_2","bill_2"),current.fields());
            assertThatThrownBy(() -> service.update(index,other)).hasMessageContaining("真实表");
            assertThat(service.update(index,next).saved()).isTrue();
        }
        jdbc.update("delete from TSS_BCOMP_CONF_NEW where bcomp_index=3");
        var lines=download().lines().toList();
        assertThat(lines).hasSize(3);
        for (int index=1; index<=2; index++) {
            var row=record(lines.get(index));
            assertThat(row.path("sourceTableName").asText()).isEqualTo("acct");
            assertThat(row.path("comparisonCode").asText()).isEqualTo("acct_"+index);
        }
    }

    @Test void marksBothDuplicateIdentitiesAndInvalidTextButAcceptsRealNumberedTables() throws Exception {
        for (int i=1;i<=4;i++) save(i,SQL,SQL);
        jdbc.update("update TSS_BCOMP_CONF_NEW set source_table_name='acct_1',bcomp_name='acct_1' where bcomp_index in (2,3)");
        origin.execute("create table acct_1(id int primary key,note varchar(128))");
        target.execute("create table acct_1(id int primary key,note varchar(128))");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set orig_sql='acct_1',dest_sql='acct_1' where bcomp_index=3");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_memo=? where bcomp_index=4","memo\u0000bad");
        var issues=failed(4,"DUPLICATE_TSS_CONFIGURATION","DUPLICATE_TSS_CONFIGURATION","INVALID_TSS_TEXT").path("issues");
        assertThat(issues.get(0).path("bcompIndex").asInt()).isEqualTo(1);
        assertThat(issues.get(1).path("bcompIndex").asInt()).isEqualTo(2);
        assertThat(issues.get(2).path("bcompIndex").asInt()).isEqualTo(4);
        jdbc.update("update TSS_BCOMP_CONF_NEW set bcomp_name='acct_2',source_table_name=null where bcomp_index=2");
        jdbc.update("update TSS_BCOMP_FIELD_NEW set field_memo=null where bcomp_index=4");
        var lines=download().lines().toList();
        assertThat(record(lines.get(2)).path("sourceTableName").asText()).isEqualTo("acct");
        assertThat(record(lines.get(3)).path("sourceTableName").asText()).isEqualTo("acct_1");
    }

    @Test void exposesAnExactIndexWhenTheBrowserCannotRepresentIt() throws Exception {
        save(9007199254740993L,SQL,"");
        var issue=failed(1,"INCOMPLETE_TSS_CONFIGURATION").at("/issues/0");
        assertThat(issue.path("bcompIndexText").asText()).isEqualTo("9007199254740993");
    }

    @Test void malformedPhysicalMappingsAreEditableAndOnlyResetByExplicitConfirmation() throws Exception {
        var service=new ConfigurationService(new ConfigurationRepository(jdbc.getDataSource(),30),()->{},1024,true);
        save(1,SQL,SQL);
        for (String bad: List.of("malformed", "{\"origin\":{\"table\":\"acct\"}}")) {
            jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set record_query_config=?",bad);
            failed(1,"INVALID_RECORD_QUERY_MAPPING");
            var current=service.find(1);
            assertThat(json.valueToTree(current).path("recordQueryInvalid").asBoolean()).isTrue();
            assertThat(current.tableSql().recordQuery()).isNull();
            assertThatThrownBy(() -> service.update(1,new ConfigurationCommand(current.basic(),current.tableSql(),current.fields())))
                .hasMessageContaining("回查映射");
            assertThatThrownBy(() -> service.copy(1,new CopyConfigurationRequest(2,"other"))).hasMessageContaining("回查映射");
            assertThat(jdbc.queryForObject("select record_query_config from TSS_BCOMP_TABLE_SQL_NEW",String.class)).isEqualTo(bad);
            var reset=new TableSqlConfiguration(1,2,SQL,SQL,new RecordQueryMapping(null,null));
            assertThat(service.update(1,new ConfigurationCommand(current.basic(),reset,current.fields())).saved()).isTrue();
            assertThat(json.valueToTree(service.find(1)).has("recordQueryInvalid")).isFalse();
            assertThat(download().lines()).hasSize(2);
        }
    }

    @Test void emptySetStillReturnsNotFound() throws Exception {
        mvc.perform(get("/api/configurations/export-tss")).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NO_TSS_CONFIGURATIONS"))
            .andExpect(header().doesNotExist("Content-Disposition"));
    }

    @Test void usesOnlyRequestScopedBusinessConnectionsOutsideMetadataTransactionAndRechecksChanges() throws Exception {
        for(int i=1;i<=12;i++) save(i,SQL,SQL);
        jdbc.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set database_driver=?", TrackingDriver.class.getName());
        TrackingDriver.opened.clear();
        try {
            assertThat(download().lines()).hasSize(13);
            assertThat(TrackingDriver.opened).hasSize(2);
            for(var c:TrackingDriver.opened) assertThat(c.isClosed()).isTrue();
            TrackingDriver.onConnect=() -> jdbc.update("update TSS_BCOMP_CONF_NEW set configuration_name='已修改' where bcomp_index=2");
            mvc.perform(get("/api/configurations/export-tss")).andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Content-Disposition"));
            for(var c:TrackingDriver.opened) assertThat(c.isClosed()).isTrue();
        } finally {
            TrackingDriver.onConnect=null;
            TrackingDriver.opened.clear();
        }
    }

    public static class TrackingDriver extends org.h2.Driver {
        static final List<Connection> opened = new ArrayList<>();
        static Runnable onConnect;
        @Override public Connection connect(String url, Properties info) throws SQLException {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (onConnect!=null) onConnect.run();
            var connection=super.connect(url,info);
            opened.add(connection);
            return connection;
        }
    }

    @Test void checksGroupedMembershipOnBothSidesOfImportedConfiguration376() throws Exception {
        String sql="select a.id,a.note from acct a where not exists (select 1 from acct c where c.id=a.id "
            +"and c.id in (select b.id from bill_2 b, acct d where b.id=d.id group by b.id having count(*)=1))";
        String targetSql="(select result_q.id,result_q.note from ("+sql+") result_q) dest";
        save(376,sql,targetSql);
        mvc.perform(get("/api/configurations/export-tss")).andExpect(status().isOk());
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set DEST_SQL=? where BCOMP_INDEX=376",
            targetSql.replace("count(*)=1","count(b.id)=1"));
        var issue=failed(1,"INVALID_CONFIGURATION_SQL").at("/issues/0");
        assertThat(issue.path("bcompIndex").asLong()).isEqualTo(376);
        assertThat(issue.path("message").asText()).contains("目标 SQL","COUNT").doesNotContain("SELECT","bill_2");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set DEST_SQL=? where BCOMP_INDEX=376",targetSql);
        String hidden=sql.replace("b.id=d.id", "b.id=d.id and (select id from acct) is not null");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set ORIG_SQL=? where BCOMP_INDEX=376",hidden);
        assertThat(failed(1,"INVALID_CONFIGURATION_SQL").at("/issues/0/message").asText()).contains("源 SQL");
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set ORIG_SQL=? where BCOMP_INDEX=376",sql);
        target.execute("drop table bill_2");
        assertThat(failed(1,"SQL_EXPLAIN_FAILED").at("/issues/0/message").asText()).contains("目标 SQL EXPLAIN");
    }

    private String download() throws Exception {
        return mvc.perform(get("/api/configurations/export-tss")).andExpect(status().isOk())
            .andExpect(header().string("Content-Disposition","attachment; filename=\"bd-tss-config.sql\""))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode record(String line) throws Exception {
        assertThat(line).matches("SELECT '[A-Za-z0-9+/]+={0,2}' AS bd_tss_config;");
        return json.readTree(Base64.getDecoder().decode(line.substring(line.indexOf('\'') + 1, line.lastIndexOf('\''))));
    }
}
