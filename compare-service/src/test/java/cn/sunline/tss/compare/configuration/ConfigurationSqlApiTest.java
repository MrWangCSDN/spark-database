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

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConfigurationSqlApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String URL = "/api/configurations";
    private static final String SELECT = "select tenant, id, amount from acct";
    private final AtomicInteger reloads = new AtomicInteger();
    private JdbcTemplate meta, origin, target;
    private MockMvc mvc;

    @BeforeEach void setUp() {
        var metadata = dataSource();
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(metadata);
        meta = new JdbcTemplate(metadata);
        origin = businessDatabase(1);
        target = businessDatabase(2);
        origin.execute("alter table acct add constraint pk_acct primary key(tenant,id)");
        origin.execute("create unique index ux_ref on acct(ref_no)");
        origin.execute("create index ix_amount on acct(amount)");
        mvc = MockMvcBuilders.standaloneSetup(new ConfigurationController(new ConfigurationService(
            new ConfigurationRepository(metadata,30), reloads::incrementAndGet, 1024, true)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1","sa","");
    }

    private JdbcTemplate businessDatabase(long id) {
        var source = dataSource();
        meta.update("""
            insert into TSS_BCOMP_DATABASE_CONFIG_NEW
            (DATABASE_ID,DATABASE_NAME,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION)
            values(?,?,?,'sa','','org.h2.Driver','0')
            """, id,"db"+id,source.getUrl());
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            create table acct(tenant int not null, id bigint not null, ref_no varchar(50),
                              amount decimal(15,2), posted date, changed timestamp)
            """);
        jdbc.execute("create table detail(id bigint primary key, extra varchar(50))");
        return jdbc;
    }

    private String body(String source, String dest, FieldRule... fields) throws Exception {
        var basic = new BasicConfiguration(7,"acct_1","core",null,null,"D","1",1,"1",64,
            "acct","日终账户",null);
        return JSON.writeValueAsString(new ConfigurationCommand(basic,
            new TableSqlConfiguration(1,2,source,dest), List.of(fields)));
    }

    private FieldRule field(String name, boolean key) {
        return new FieldRule(name,"1","保留设置",7,7,key ? "1":"0","1",9L,"0","ignore","1");
    }

    private JsonNode request(String action,int expected,String body) throws Exception {
        var builder = switch (action) {
            case "preview" -> post(URL+"/analyze-sql");
            case "create" -> post(URL);
            case "edit" -> put(URL+"/7");
            default -> throw new IllegalArgumentException();
        };
        var result = mvc.perform(builder.contentType(APPLICATION_JSON).content(body))
            .andExpect(status().is(expected)).andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private JsonNode exportedConfiguration() throws Exception {
        var bytes = new TssConfigurationExporter(meta.getDataSource(),30,100).export();
        var payload = new String(bytes,java.nio.charset.StandardCharsets.UTF_8).split("'")[1];
        return JSON.readTree(java.util.Base64.getDecoder().decode(payload));
    }

    @Test void previewsWithoutWritingAndSavesFromEmptyFieldsWithACompleteCompositeKey() throws Exception {
        String command = body(SELECT+" where amount > 0", "select id, amount, tenant from acct where amount >= 0");
        var result = request("preview",200,command);
        assertThat(result.path("keyOptions")).hasSize(1);
        assertThat(result.at("/keyOptions/0/type").asText()).isEqualTo("PRIMARY_KEY");
        assertThat(result.at("/keyOptions/0/columns").toString()).isEqualTo("[\"TENANT\",\"ID\"]");
        assertThat(meta.queryForObject("select count(*) from TSS_BCOMP_CONF_NEW",Integer.class)).isZero();
        assertThat(reloads).hasValue(0);
        var saved = request("create",201,command).path("configuration");
        assertThat(saved.path("fields")).hasSize(3);
        assertThat(saved.at("/fields/0/name").asText()).isEqualTo("TENANT");
        assertThat(saved.at("/fields/0/newIndex").asInt()).isEqualTo(3);
        assertThat(saved.at("/fields/1/newIndex").asInt()).isEqualTo(1);
        assertThat(saved.at("/fields/0/indexFlag").asText()).isEqualTo("1");
        assertThat(saved.at("/fields/1/indexFlag").asText()).isEqualTo("1");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("0");
        assertThat(saved.at("/fields/2/type").asText()).isEqualTo("1");
        assertThat(saved.at("/tableSql/origSql").asText()).isEqualTo("("+SELECT+" where amount > 0) orig");
        assertThat(reloads).hasValue(1);
    }

    @Test void onlyUniqueIndexIsAutomaticallySelectedAndExistingSettingsFollowFieldNames() throws Exception {
        String sql = "(select ref_no,amount,posted,changed from acct) orig";
        var saved = request("create",201,body(sql,sql,new FieldRule("amount","2","保留设置",7,7,"0","1",9L,"0","ignore","1"),field("REMOVED",false))).path("configuration");
        assertThat(saved.path("fields")).hasSize(4);
        assertThat(saved.at("/fields/0/indexFlag").asText()).isEqualTo("1");
        var amount = saved.at("/fields/1");
        assertThat(amount.path("type").asText()).isEqualTo("2");
        assertThat(amount.path("memo").asText()).isEqualTo("保留设置");
        assertThat(amount.path("enumIndex").asLong()).isEqualTo(9);
        assertThat(amount.path("ignoreValue").asText()).isEqualTo("ignore");
        assertThat(amount.path("oldIndex").asLong()).isEqualTo(2);
        assertThat(saved.at("/fields/2/type").asText()).isEqualTo("1");
        assertThat(saved.at("/fields/3/type").asText()).isEqualTo("1");
        assertThat(saved.at("/tableSql/origSql").asText()).isEqualTo(sql);
    }

    @Test void multipleCandidatesRequireAWholeChoiceAndRecheckOnSave() throws Exception {
        String sql = "select * from acct";
        var decision = request("create",400,body(sql,sql));
        assertThat(decision.path("code").asText()).isEqualTo("BUSINESS_KEY_SELECTION_REQUIRED");
        var analysis = decision.path("analysis");
        assertThat(analysis.path("fields")).hasSize(6);
        assertThat(analysis.path("keyOptions")).hasSize(2);
        assertThat(analysis.at("/keyOptions/0/type").asText()).isEqualTo("PRIMARY_KEY");
        assertThat(analysis.at("/keyOptions/1/name").asText()).isEqualTo("UX_REF");
        analysis.path("fields").forEach(f -> assertThat(f.path("indexFlag").asText()).isEqualTo("0"));
        for (FieldRule[] keys : List.of(new FieldRule[]{field("id",true)},
                new FieldRule[]{field("tenant",true),field("id",true),field("ref_no",true)},
                new FieldRule[]{field("amount",true)})) {
            assertThat(request("create",400,body(sql,sql,keys)).path("code").asText()).isEqualTo("INVALID_BUSINESS_KEY");
        }
        assertThat(reloads).hasValue(0);
        var saved = request("create",201,body(sql,sql,field("ref_no",true))).path("configuration");
        assertThat(saved.at("/fields/0/indexFlag").asText()).isEqualTo("0");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("1");
        origin.execute("drop index ux_ref");
        assertThat(request("edit",400,body(sql,sql,field("ref_no",true))).path("code").asText())
            .isEqualTo("INVALID_BUSINESS_KEY");
        assertThat(reloads).hasValue(1);
    }

    @Test void incompleteCompositeAndOrdinaryIndexesCannotBeUsedEvenThroughDirectSave() throws Exception {
        for (String sql : List.of("select amount from acct","select id, amount from acct",
                "select tenant, max(amount) as amount from acct group by tenant",
                "select max(id) as id, amount from acct group by amount")) {
            var error = request("create",400,body(sql,sql,field("AMOUNT",true)));
            assertThat(error.path("code").asText()).as(sql).isEqualTo("SQL_KEY_NOT_COVERED");
            assertThat(error.path("message").asText()).contains("查询字段中没有覆盖主键或者唯一索引所有字段");
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void previewRejectsDifferentMainTablesEvenWithMatchingFieldsAndAliases() throws Exception {
        target.execute("create table acct_archive as select * from acct where 1=0");
        String other="select acct.tenant,acct.id,acct.amount from acct_archive acct";
        var error=request("preview",400,body(SELECT,other));
        assertThat(error.path("code").asText()).isEqualTo("SQL_MAIN_TABLE_MISMATCH");
        assertThat(error.path("message").asText()).contains("源 SQL","目标 SQL","主表不一致","源端主表 acct，目标端主表 acct_archive");
        assertThat(error.has("keyOptions")).isFalse();
        assertThat(reloads).hasValue(0);
    }

    @Test void createRejectsARealTableNamedLikeTheConfigurationCode() throws Exception {
        target.execute("create table acct_1 as select * from acct where 1=0");
        var error=request("create",400,body("acct","acct_1",field("ref_no",true)));
        assertThat(error.path("code").asText()).isEqualTo("SQL_MAIN_TABLE_MISMATCH");
        assertThat(meta.queryForObject("select count(*) from TSS_BCOMP_CONF_NEW",Integer.class)).isZero();
        assertThat(reloads).hasValue(0);
    }

    @Test void updateRejectsAnotherFirstTableHiddenInsideAxonWrapperAndPreservesExistingExport() throws Exception {
        request("create",201,body(SELECT,SELECT));
        var exporter=new TssConfigurationExporter(meta.getDataSource(),30,100);
        byte[] before=exporter.export();
        target.execute("create table acct_history as select * from acct where 1=0");
        String other="(select result_q.tenant,result_q.id,result_q.amount from ("
            +"select h.tenant,h.id,h.amount from acct_history h join acct a on a.id=h.id "
            +"where exists (select 1 from acct b where b.id=h.id)) result_q) dest";
        var error=request("edit",400,body(SELECT,other,field("tenant",true),field("id",true)));
        assertThat(error.path("code").asText()).isEqualTo("SQL_MAIN_TABLE_MISMATCH");
        assertThat(error.path("message").asText()).contains("acct_history");
        assertThat(exporter.export()).isEqualTo(before);
        assertThat(reloads).hasValue(1);
    }

    @Test void aCaseDistinctQuotedTableIsNotTheSamePhysicalMainTable() throws Exception {
        // In H2 unquoted acct resolves to ACCT. Quoted "acct" is a second real table.
        target.execute("create table \"acct\" as select * from acct where 1=0");
        var error=request("create",400,body(SELECT,"select tenant,id,amount from \"acct\""));
        assertThat(error.path("code").asText()).isEqualTo("SQL_MAIN_TABLE_MISMATCH");
        assertThat(error.path("message").asText()).contains("ACCT","acct");
        assertThat(reloads).hasValue(0);
    }

    @Test void logicalMainTableIsIndependentOfSchemaAliasAndColumnOrder() throws Exception {
        target.execute("create schema new_core");
        target.execute("create table new_core.acct as select * from acct where 1=0");
        String source="select a.tenant,a.id,a.amount from public.acct a join detail d on d.id=a.id";
        String other="select t.amount,t.tenant,t.id from new_core.\"ACCT\" t where t.amount>0";
        var saved=request("create",201,body(source,other)).path("configuration");
        assertThat(saved.at("/basic/sourceTableName").asText()).isEqualTo("acct");
        assertThat(saved.at("/fields/0/newIndex").asInt()).isEqualTo(2);
        assertThat(saved.at("/fields/2/newIndex").asInt()).isEqualTo(1);
    }

    @Test void rejectsForeignMissingDuplicateOrDifferentFieldsWithTheSideAndName() throws Exception {
        for (String invalid : List.of("select tenant,id,extra as amount from acct",
                "select a.tenant,a.id,d.extra as balance from acct a join detail d on d.id=a.id",
                "select a.tenant,a.id,d.extra from acct a join detail d on d.id=a.id",
                "select tenant,id,extra from acct")) {
            var error = request("create",400,body(invalid,invalid));
            assertThat(error.path("code").asText()).as(invalid).isEqualTo("SQL_FIELD_NOT_FOUND");
            assertThat(error.path("message").asText()).contains("源", "查询字段", "表中不存在").containsIgnoringCase("extra");
        }
        String mismatch = "select id,tenant,posted from acct";
        var error = request("create",400,body(SELECT,mismatch));
        assertThat(error.path("code").asText()).isEqualTo("SQL_FIELDS_MISMATCH");
        assertThat(error.path("message").asText()).contains("源 SQL", "目标 SQL", "查询字段不一致","AMOUNT","POSTED");
        String duplicate = "select id,tenant,id as \"id\" from acct";
        assertThat(request("preview",400,body(duplicate,duplicate)).path("message").asText()).contains("重复");
        assertThat(reloads).hasValue(0);
    }

    @Test void validatesBothActualDatabasesAndPreservesSavedAggregateOnExplainError() throws Exception {
        request("create",201,body(SELECT,SELECT));
        origin.execute("alter table acct add column only_on_source int");
        String sameSql = SELECT+" where only_on_source=1";
        var error = request("edit",400,body(sameSql,sameSql,field("TENANT",true),field("ID",true)));
        assertThat(error.path("message").asText()).contains("目标", "EXPLAIN").containsIgnoringCase("only_on_source");
        assertThat(error.toString()).doesNotContain("jdbc:", "org.h2.", "SELECT * FROM (", "SQL statement:");
        assertThat(meta.queryForObject("select ORIG_SQL from TSS_BCOMP_TABLE_SQL_NEW",String.class))
            .isEqualTo("("+SELECT+") orig");
        assertThat(meta.queryForObject("select count(*) from TSS_BCOMP_FIELD_NEW",Integer.class)).isEqualTo(3);
        assertThat(reloads).hasValue(1);
    }

    private static final String GROUPED = """
        from acct a left join (
            select f.id, sum(f.id) as delta from detail f where f.id>0 group by f.id
        ) g on g.id=a.id
        where not exists (select 1 from detail x where x.id=a.id and x.extra='skip')""";

    @Test void groupedAdjustmentWorksInAxonWrapperAndCanSupplyAKeyLabel() throws Exception {
        String sql="select a.tenant, a.id, (a.amount + coalesce(g.delta,0)) as amount "+GROUPED;
        String shell="(select result_q.tenant, result_q.id, result_q.amount from ("+sql+") result_q) orig";
        var preview=request("preview",200,body(SELECT,sql));
        assertThat(preview.at("/keyOptions/0/columns").toString()).isEqualTo("[\"TENANT\",\"ID\"]");
        var saved=request("create",201,body(shell,SELECT)).path("configuration");
        assertThat(saved.path("fields")).hasSize(3);
        assertThat(saved.at("/fields/2/name").asText()).isEqualTo("AMOUNT");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("0");
        assertThat(exportedConfiguration().path("origSql").asText()).isEqualTo(shell);
        String computed="select a.tenant, a.id + g.delta as id, a.amount "+GROUPED;
        var updated=request("edit",200,body(computed,SELECT)).path("configuration");
        assertThat(updated.at("/fields/1/indexFlag").asText()).isEqualTo("1");
        assertThat(exportedConfiguration().at("/fields/1/key").asBoolean()).isTrue();
    }

    @Test void groupedCountStillChecksEveryNestedClauseAndRequiresReadOnlySql() throws Exception {
        String sql="select a.tenant,a.id,a.amount+g.delta as amount "+GROUPED.replace("sum(f.id)","COUNT ( * )");
        assertThat(request("preview",200,body(sql,SELECT)).path("fields")).hasSize(3);
        for (String bad : List.of(sql.replace("f.id>0", "unapproved(f.id)>0"),
                sql.replace("f.id>0","f.id=?"), sql.replace("group by f.id","group by f.id for update"),
                sql.replace("from detail f", "into scratch from detail f"), sql+"; delete from detail")) {
            assertThat(request("create",400,body(bad,SELECT)).path("code").asText())
                .as(bad).isEqualTo("INVALID_CONFIGURATION_SQL");
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void groupedExpressionsRecognizeOnlyTheNamedAggregatesInTheirOwnScope() throws Exception {
        String sql = """
            select a.tenant,a.id,coalesce("GroupA"."Delta",0) + a.amount + g2.num as amount
            from acct a join (
                select f.id as ref, sum(f.id) as "Delta" from detail f group by f.id
            ) "GroupA" on "GroupA".ref=a.id
            left outer join (
                select b.id, count(*) as num from detail b group by b.id
            ) g2 on g2.id=a.id""";
        assertThat(request("preview",200,body(sql,SELECT)).path("fields")).hasSize(3);
        String wrong=sql.replace("g2.num as amount", "g2.id as amount");
        assertThat(request("preview",400,body(wrong,SELECT)).path("code").asText()).isEqualTo("SQL_FIELD_NOT_FOUND");
    }

    @Test void rejectsStandaloneTotalsGroupKeysAndForeignFieldsWithinGroupedCalculations() throws Exception {
        for (String expr : List.of("g.delta", "coalesce(g.delta,0)", "a.amount + g.id", "a.amount + delta")) {
            String sql="select a.tenant, a.id,"+expr+" as amount "+GROUPED;
            var error=request("create",400,body(sql,SELECT));
            assertThat(error.path("code").asText()).as(expr).isEqualTo("SQL_FIELD_NOT_FOUND");
            if (expr.startsWith("g.") || expr.startsWith("coalesce")) {
                assertThat(error.path("message").asText()).as(expr).contains("汇总列", "主表", "不能单独输出");
            }
        }
        String sql="select a.tenant,a.id,a.amount+g.delta as amount "+GROUPED;
        for (String bad : List.of(sql.replace("sum(f.id)", "f.id"),
                sql.replace("group by f.id", "group by f.id limit 1"),
                sql.replace("detail f", "(select id from detail) f"),
                sql.replace("left join", "right join"))) {
            assertThat(request("create",400,body(bad,SELECT)).path("code").asText())
                .as(bad).isEqualTo("SQL_FIELD_NOT_FOUND");
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void acceptsAxonShellMainStarJoinsExistsAndDatePlaceholder() throws Exception {
        String template = "(select result_q.\"TENANT\" as \"tenant\", result_q.\"ID\" as \"id\" from (\n"
            +"select a.tenant,a.id from acct a join detail d on a.id=d.id "
            +"where exists(select 1 from detail x where x.id=a.id) and '${HDRQ}'='20261214'\n) result_q) ";
        var saved=request("create",201,body(template+"orig",template+"dest")).path("configuration");
        assertThat(saved.at("/tableSql/origSql").asText()).isEqualTo(template+"orig");
        assertThat(saved.path("fields")).hasSize(2);
        String star="select a.* from acct a join detail d on a.id=d.id";
        assertThat(request("preview",200,body(star,star)).path("fields")).hasSize(6);
        var table=request("preview",200,body("acct","acct"));
        assertThat(table.path("fields")).hasSize(6);
    }

    @Test void completeUniqueIndexHonorsAllColumnsAndPersistsTheChoiceInBackfillOrder() throws Exception {
        origin.execute("create unique index ux_posted on acct(posted,amount)");
        String projected = "select amount, posted, ref_no from acct";
        var options = request("preview",200,body(projected,projected)).path("keyOptions");
        assertThat(options).hasSize(2);
        assertThat(options.at("/0/columns").toString()).isEqualTo("[\"POSTED\",\"AMOUNT\"]");
        String partial = "select posted from acct";
        assertThat(request("create",400,body(partial,partial)).path("code").asText()).isEqualTo("SQL_KEY_NOT_COVERED");
        var data = body(projected,"select ref_no, amount, posted from acct", field("amount",true),field("posted",true));
        request("create",201,data);
        var row = exportedConfiguration();
        assertThat(row.at("/fields/0/key").asBoolean()).isTrue();
        assertThat(row.at("/fields/1/key").asBoolean()).isTrue();
        assertThat(row.at("/fields/2/key").asBoolean()).isFalse();
        assertThat(row.at("/fields/2/newIndex").asInt()).isEqualTo(1);
        assertThat(row.path("origSql").asText()).isEqualTo("("+projected+") orig");
    }

    @Test void savesTheSqlSourceIndependentlyOfItsConfigurationSuffixAndRejectsSwitchingTables() throws Exception {
        var command=(com.fasterxml.jackson.databind.node.ObjectNode)JSON.readTree(body(SELECT,SELECT));
        var basic=(com.fasterxml.jackson.databind.node.ObjectNode)command.get("basic");
        basic.remove("sourceTableName");
        var saved=request("create",201,command.toString()).path("configuration");
        assertThat(saved.at("/basic/name").asText()).isEqualTo("acct_1");
        assertThat(saved.at("/basic/sourceTableName").asText()).isEqualToIgnoringCase("acct");
        var sql=(com.fasterxml.jackson.databind.node.ObjectNode)command.get("tableSql");
        sql.put("origSql","select id from detail");
        sql.put("destSql","select id from detail");
        var error=request("edit",400,command.toString());
        assertThat(error.path("code").asText()).isEqualTo("SQL_SOURCE_TABLE_MISMATCH");
        assertThat(error.path("message").asText()).containsIgnoringCase("acct").containsIgnoringCase("detail");
        assertThat(reloads).hasValue(1);
        assertThat(meta.queryForObject("select ORIG_SQL from TSS_BCOMP_TABLE_SQL_NEW",String.class)).contains("acct");
    }

    @Test void rejectsAnExplicitWrongSourceAndAllowsLegacyCodeFallbackOnlyForTheSameTable() throws Exception {
        String mismatched=body("select id from detail","select id from detail");
        assertThat(request("create",400,mismatched).path("code").asText()).isEqualTo("SQL_SOURCE_TABLE_MISMATCH");
        request("create",201,body(SELECT,SELECT));
        meta.update("update TSS_BCOMP_CONF_NEW set SOURCE_TABLE_NAME=BCOMP_NAME");
        String legacy=body(SELECT+" where amount>0",SELECT).replace("\"sourceTableName\":\"acct\"","\"sourceTableName\":\"acct_1\"");
        var saved=request("edit",200,legacy).path("configuration");
        assertThat(saved.at("/basic/sourceTableName").asText()).isEqualTo("acct_1");
        var wrong=mismatched.replace("\"sourceTableName\":\"acct\"","\"sourceTableName\":\"acct_1\"");
        assertThat(request("edit",400,wrong).path("code").asText()).isEqualTo("SQL_SOURCE_TABLE_MISMATCH");
        assertThat(reloads).hasValue(2);
    }

    @Test void expressionMustUseTheMainTableEvenIfItsAliasMatchesARealField() throws Exception {
        String from = " from acct a join detail d on d.id=a.id";
        String prefix = "select a.tenant, a.id, ";
        String valid = prefix+"round(a.amount,2) as amount"+from;
        var good = request("preview",200,body(valid,prefix+"a.amount"+from));
        assertThat(good.path("fields")).hasSize(3);
        for (String projection : List.of("upper(d.extra) as ref_no",
                "case when d.id>0 then a.amount else 0 end as amount",
                "(select max(x.id) from detail x) as amount")) {
            String query = prefix+projection+from;
            var rejected=request("create",400,body(query,query));
            assertThat(rejected.path("code").asText()).as(query).isEqualTo("SQL_FIELD_NOT_FOUND");
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void matchesDifferentMainColumnsByResultAliasAndExportsBothPositions() throws Exception {
        origin.execute("alter table acct add old_amt decimal(15,2)");
        target.execute("alter table acct add new_amt decimal(15,2)");
        String source="select a.tenant,a.id,a.old_amt as balance from acct a join detail d on d.id=a.id";
        String other="select new_amt as \"Balance\",id,tenant from acct";
        String command=body(source,other,field("balance",false));
        var preview=request("preview",200,command);
        assertThat(preview.path("fields")).hasSize(3);
        assertThat(preview.at("/fields/2/name").asText()).isEqualTo("balance");
        assertThat(preview.at("/fields/2/memo").asText()).isEqualTo("保留设置");
        assertThat(preview.at("/fields/2/indexFlag").asText()).isEqualTo("0");
        assertThat(preview.at("/keyOptions/0/columns").toString()).isEqualTo("[\"TENANT\",\"ID\"]");
        request("create",201,command);
        var row=exportedConfiguration();
        assertThat(row.path("origSql").asText()).isEqualTo("("+source+") orig");
        assertThat(row.path("destSql").asText()).isEqualTo("("+other+") dest");
        var alias=row.at("/fields/2");
        assertThat(alias.path("name").asText()).isEqualTo("balance");
        assertThat(alias.path("oldIndex").asInt()).isEqualTo(3);
        assertThat(alias.path("newIndex").asInt()).isEqualTo(1);
        assertThat(alias.path("key").asBoolean()).isFalse();
    }

    @Test void ordinaryAliasCanMatchAColumnOrANamedExpressionThroughAnAxonWrapper() throws Exception {
        String other="select tenant,id,round(id,2) as amount from acct";
        request("create",201,body(SELECT,other));
        String source="(select result_q.tenant,result_q.id,result_q.balance from "
            +"(select tenant,id,round(amount,2) as balance from acct) result_q) orig";
        var saved=request("edit",200,body(source,other.replace("as amount","as balance"))).path("configuration");
        assertThat(saved.at("/fields/2/name").asText()).isEqualTo("BALANCE");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("0");
        var error=request("edit",400,body(source,other));
        assertThat(error.path("code").asText()).isEqualTo("SQL_FIELDS_MISMATCH");
        assertThat(error.path("message").asText()).contains("BALANCE","AMOUNT");
        assertThat(reloads).hasValue(2);
    }

    @Test void renamedKeyMembersDoNotCoverTheOriginalKeyEvenWhenBothSidesAgree() throws Exception {
        for (String sql : List.of("select tenant,id as id1 from acct",
                "select ref_no as reference_no,amount from acct",
                "select q.tenant,q.id as id1 from (select tenant,max(id) as id from acct group by tenant) q")) {
            for (String action : List.of("preview","create")) {
                var error=request(action,400,body(sql,sql));
                assertThat(error.path("code").asText()).as(sql).isEqualTo("SQL_KEY_NOT_COVERED");
                assertThat(error.path("message").asText()).contains("结果列名",
                    sql.contains("ref_no") ? "唯一索引 UX_REF 缺少 REF_NO" : "主键缺少 ID");
            }
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void aggregateKeyLabelsSurviveAxonProjectionSaveAndBackfillExport() throws Exception {
        String grouped="select a.tenant, max(a.id) as last_id, sum(a.amount) as amount from acct a "
            +"where exists (select 1 from acct x where x.tenant=a.tenant and x.id=a.id) group by a.tenant";
        String source="(select result_q.tenant, result_q.last_id as id, result_q.amount from ("+grouped+") result_q) orig";
        String other="select amount,coalesce(id,0) as \"Id\",tenant from acct";
        var command=body(source,other);
        var preview=request("preview",200,command);
        assertThat(preview.at("/keyOptions/0/columns").toString()).isEqualTo("[\"TENANT\",\"ID\"]");
        var saved=request("create",201,command).path("configuration");
        assertThat(saved.at("/fields/1/indexFlag").asText()).isEqualTo("1");
        var row=exportedConfiguration();
        assertThat(row.path("origSql").asText()).isEqualTo(source);
        assertThat(row.at("/fields/0/key").asBoolean()).isTrue();
        assertThat(row.at("/fields/0/newIndex").asInt()).isEqualTo(3);
        assertThat(row.at("/fields/1/key").asBoolean()).isTrue();
        assertThat(row.at("/fields/2/key").asBoolean()).isFalse();
    }

    @Test void mainColumnOrExpressionMaySupplyAKeyLabelOnEitherSide() throws Exception {
        for (String expression : List.of("amount", "id+1", "1")) {
            String sql="select tenant,"+expression+" as id,amount from acct";
            for (String command : List.of(body(SELECT,sql),body(sql,SELECT))) {
                var preview=request("preview",200,command);
                assertThat(preview.at("/fields/1/indexFlag").asText()).as(expression).isEqualTo("1");
            }
        }
        String repeated="select tenant,id as id1,amount as id from acct";
        var saved=request("create",201,body(repeated,repeated)).path("configuration");
        assertThat(saved.at("/fields/1/indexFlag").asText()).isEqualTo("0");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("1");
    }

    @Test void calculatedPrimaryAndUniqueKeysStillRequireAnExplicitCompleteChoice() throws Exception {
        String sql="select tenant,max(id) as id,max(ref_no) as ref_no from acct group by tenant";
        var response=request("create",400,body(sql,sql));
        assertThat(response.path("code").asText()).isEqualTo("BUSINESS_KEY_SELECTION_REQUIRED");
        assertThat(response.at("/analysis/keyOptions/0/type").asText()).isEqualTo("PRIMARY_KEY");
        assertThat(response.at("/analysis/keyOptions/1/type").asText()).isEqualTo("UNIQUE_INDEX");
        assertThat(request("create",400,body(sql,sql,field("id",true))).path("code").asText())
            .isEqualTo("INVALID_BUSINESS_KEY");
        var saved=request("create",201,body(sql,sql,field("ref_no",true))).path("configuration");
        assertThat(saved.at("/fields/1/indexFlag").asText()).isEqualTo("0");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("1");
    }

    @Test void aRenamedPrimaryKeyIsOrdinaryAndOnlyTheIntactUniqueIndexIsSelectable() throws Exception {
        String sql="select tenant,id as id1,ref_no from acct";
        var preview=request("preview",200,body(sql,sql));
        assertThat(preview.path("keyOptions")).hasSize(1);
        assertThat(preview.at("/keyOptions/0/type").asText()).isEqualTo("UNIQUE_INDEX");
        assertThat(preview.at("/keyOptions/0/columns").toString()).isEqualTo("[\"REF_NO\"]");
        assertThat(preview.at("/fields/1/name").asText()).isEqualTo("ID1");
        assertThat(preview.at("/fields/1/indexFlag").asText()).isEqualTo("0");
        for (String key : List.of("id","id1")) {
            var error=request("create",400,body(sql,sql,field("tenant",true),field(key,true)));
            assertThat(error.path("code").asText()).isEqualTo("INVALID_BUSINESS_KEY");
            assertThat(error.path("message").asText()).contains("结果列名");
            if (key.equals("id")) assertThat(error.path("message").asText()).containsIgnoringCase("缺少 id");
        }
        var saved=request("create",201,body(sql,sql)).path("configuration");
        assertThat(saved.at("/fields/2/indexFlag").asText()).isEqualTo("1");
        assertThat(saved.at("/fields/1/indexFlag").asText()).isEqualTo("0");
        String both="select tenant,id,id as id1,ref_no as reference_no from acct";
        var updated=request("edit",200,body(both,both)).path("configuration");
        assertThat(updated.at("/fields/1/indexFlag").asText()).isEqualTo("1");
        assertThat(updated.at("/fields/2/indexFlag").asText()).isEqualTo("0");
        assertThat(updated.at("/fields/3/indexFlag").asText()).isEqualTo("0");
    }

    @Test void joinedColumnsCannotImpersonateMainKeysUsingAnAliasOrMergedOutput() throws Exception {
        String good="select a.tenant,a.id from acct a join detail d on d.id=a.id";
        assertThat(request("preview",200,body(good,good)).path("keyOptions")).hasSize(1);
        String invalid="select a.tenant,\"a\".id from acct a join detail \"a\" on 1=1";
        assertThat(request("create",400,body(invalid,invalid)).path("code").asText())
            .isEqualTo("SQL_FIELD_NOT_FOUND");
        // H2 rejects the unqualified column during EXPLAIN. PostgreSQL resolves it to the right side.
        String merged="select a.tenant,id from acct a right join detail d using(id)";
        var error=request("create",400,body(merged,merged));
        assertThat(error.path("code").asText()).isEqualTo("SQL_EXPLAIN_FAILED");
        assertThat(error.path("message").asText()).containsIgnoringCase("ambiguous").contains("ID");
        assertThat(reloads).hasValue(0);
    }

    @Test void zeroRowMetadataDoesNotEvaluateBusinessRows() throws Exception {
        origin.execute("insert into acct(tenant,id,amount) values(1,1,0)");
        target.execute("insert into acct(tenant,id,amount) values(1,1,0)");
        String query = "select tenant, id, 1/amount as amount from acct";
        assertThat(request("create",201,body(query,query)).at("/configuration/fields")).hasSize(3);
    }

    @Test void errorsDoNotExposeLiteralValuesOrConnectionInformation() throws Exception {
        String query = "select tenant,id,'private-value' from acct";
        var response = request("preview",400,body(query,query));
        assertThat(response.toString()).doesNotContain("private-value");
        var diagnostic = ConfigurationSqlInspector.diagnostic(new java.sql.SQLException(
            "invalid field amount jdbc:mysql://example:9000/db?password=abc token=secret\nSQL statement: SELECT * FROM acct"));
        assertThat(diagnostic).contains("amount").doesNotContain("example","jdbc:","abc","secret","SELECT");
        meta.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_URL='jdbc:missing:private-server', DATABASE_PASSWORD='secret' where DATABASE_ID=2");
        assertThat(request("create",400,body(SELECT,SELECT)).toString())
            .contains("SQL_DATABASE_UNAVAILABLE","目标").doesNotContain("jdbc:","private-server","secret");
        assertThat(reloads).hasValue(0);
    }

    @Test void changedDatabaseCannotBeWrittenAfterAnEarlierSuccessfulCheck() throws Exception {
        var repository=new ConfigurationRepository(meta.getDataSource(),30);
        var analyzer=new ConfigurationSqlAnalyzer(repository);
        var checked=analyzer.inspect(JSON.readValue(body(SELECT,SELECT),ConfigurationCommand.class));
        meta.update("update TSS_BCOMP_DATABASE_CONFIG_NEW set DATABASE_USER='another_user' where DATABASE_ID=2");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> analyzer.verifyConnections(checked))
            .isInstanceOf(cn.sunline.tss.compare.api.ApiException.class).hasMessageContaining("数据库连接已变更");
    }

    @Test void rejectsOtherStatementsBeforeConnectingOrChangingData() throws Exception {
        for(String sql : List.of("explain analyze "+SELECT, "update acct set amount=0", SELECT+"; delete from acct",
            "select tenant,id into backup from acct",SELECT+" for update",
            "with d as (delete from acct returning *) select * from d")) {
            var reply=request("create",400,body(sql,SELECT,field("ID",true)));
            assertThat(reply.path("code").asText()).as(sql).isEqualTo("INVALID_CONFIGURATION_SQL");
        }
        assertThat(reloads).hasValue(0);
    }

    @Test void groupedInKeepsTheMainKeyAndSqlAcrossPreviewSaveEditAndExport() throws Exception {
        String sql="""
            select a.tenant,a.id,a.amount from acct a
            where not exists (select 1 from detail c where c.id=a.id and c.id in (
                select b.id from detail b, acct d where b.id=d.id group by b.id having count(*) = 1
            ))""";
        String target="(select result_q.tenant,result_q.id,result_q.amount from ("+sql+") result_q) dest";
        var preview=request("preview",200,body(sql,target));
        assertThat(preview.at("/keyOptions/0/columns").toString()).isEqualTo("[\"TENANT\",\"ID\"]");
        var saved=request("create",201,body(sql,target)).path("configuration");
        assertThat(saved.path("fields")).hasSize(3);
        assertThat(saved.at("/tableSql/destSql").asText()).isEqualTo(target);
        String edited=sql.replace("count(*) = 1","count(1) >= 2");
        request("edit",200,body(edited,target));
        var exported=exportedConfiguration();
        assertThat(exported.path("origSql").asText()).isEqualTo("("+edited+") orig");
        assertThat(exported.path("destSql").asText()).isEqualTo(target);
        assertThat(exported.path("fields")).hasSize(3);
        assertThat(exported.at("/fields/1/key").asBoolean()).isTrue();
        var invalid=body(edited,target.replace("count(*) = 1","count(b.id) = 1"));
        for (String mode : List.of("preview","edit"))
            assertThat(request(mode,400,invalid).path("message").asText()).contains("目标 SQL","COUNT");
        assertThat(exportedConfiguration()).isEqualTo(exported);
    }
}
