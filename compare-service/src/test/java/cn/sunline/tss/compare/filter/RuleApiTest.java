package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RuleApiTest {
    static final String RULES = "/api/difference-rules", RUNS = "/api/difference-filter-runs";
    final ObjectMapper json = new ObjectMapper();
    final String runId = id(), otherId = id(), missing = id();
    JdbcTemplate jdbc;
    MockMvc mvc;

    void setup(MetadataDbType type) {
        String mode = type == MetadataDbType.GDB ? "MySQL" : "PostgreSQL";
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+id()+";MODE="+mode+";LOCK_TIMEOUT=12000;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        Clock clock = Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"), ZoneId.of("Asia/Shanghai"));
        var store = new FilterStore(ds, MetadataSqlDialect.forType(type), clock);
        var rules = new DifferenceRules(store);
        mvc = MockMvcBuilders.standaloneSetup(new FilterController(rules, new SavedFilters(store,rules)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
        for (int i=1;i<=2;i++) {
            jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_SAMPLE_LIMIT) VALUES(?,'2',-1)",i);
            jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE) VALUES(?,'Amount','2'),(?,'memo','1')",i,i);
        }
        try(var conn=ds.getConnection()){
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(conn,1);
            cn.sunline.tss.compare.storage.FullSampleTables.ensure(conn,2);
        }catch(java.sql.SQLException e){throw new AssertionError(e);}
        archive(runId,1);
        archive(otherId,2);
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void configurationsOfTheSameSourceUseOnlyTheirOwnRecordsAndActiveRules(MetadataDbType dialect) throws Exception {
        setup(dialect);
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET SOURCE_TABLE_NAME='same_business_table'");
        jdbc.update("DELETE FROM TSS_BCOMP_FD_2 WHERE LINE_RESULT='2'");
        String rule=create("skip original side","difference_type=3","ROW",List.of());
        var clock=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
        var filters=SavedFilters.forDataSource(jdbc.getDataSource(),MetadataSqlDialect.forType(dialect),clock);
        var first=filters.current(runId,false);
        var second=filters.current(otherId,false);
        assertThat(first.tableName()).isEqualTo("TSS_BCOMP_FD_1");
        assertThat(first.summary().remainingOnlyOriginCount()).isZero();
        assertThat(first.summary().originalOnlyDestinationCount()).isOne();
        assertThat(second.tableName()).isEqualTo("TSS_BCOMP_FD_2");
        assertThat(second.summary().remainingOnlyOriginCount()).isOne();
        assertThat(second.summary().originalOnlyDestinationCount()).isZero();
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=NULL WHERE BCOMP_INDEX=1");
        var paused=filters.current(runId,false);
        assertThat(paused.ignoreSqlAllowed()).isFalse();
        assertThat(paused.summary().remainingOnlyOriginCount()).isOne();
        assertThat(paused.revision()).isNotEqualTo(first.revision());
        assertThat(filters.get(first.summary().filterId()).remainingOnlyOriginCount()).isZero();
        mvc.perform(get(RULES+"/"+rule)).andExpect(status().isOk());
        mvc.perform(delete(RULES+"/"+rule).param("version","1")).andExpect(status().isNoContent());
    }

    @Test void simultaneousBindingSeesTheCommittedDowngradeOnAnotherConnection() throws Exception {
        setup(MetadataDbType.GAUSSDB);
        var executor=Executors.newSingleThreadExecutor();
        try(var changing=jdbc.getDataSource().getConnection()) {
            changing.setAutoCommit(false);
            try(var statement=changing.createStatement()) {
                statement.executeUpdate("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=5 WHERE BCOMP_INDEX=1");
                var started=new CountDownLatch(1);
                var binding=executor.submit(()->{
                    started.countDown();
                    return postJson(RULES,draft("locked","1=1","ROW",List.of(),List.of(1)),422);
                });
                assertThat(started.await(3,TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(()->binding.get(200,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                changing.commit();
                assertThat(binding.get(5,TimeUnit.SECONDS).path("code").asText()).isEqualTo("RULE_REQUIRES_FULL_SAMPLES");
                assertThat(count("BIND")).isZero();
            }
        } finally {executor.shutdownNow();}
    }

    @Test void forbidsSampledBindingInValidationAndCreation() throws Exception {
        setup(MetadataDbType.GDB);
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=0 WHERE BCOMP_INDEX=2");
        var rule=draft("sample","1=1","ROW",List.of(),List.of(1,2));
        for (String path:List.of(RULES+"/validate",RULES))
            assertThat(postJson(path,rule,422).path("code").asText()).isEqualTo("RULE_REQUIRES_FULL_SAMPLES");
    }

    void archive(String id, int configuration) {
        String context = """
            {"version":1,"fields":[{"name":"Amount","comparisonType":"2"},{"name":"memo","comparisonType":"1"}]}
            """;
        jdbc.update("""
            INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,
            QUERY_CONTEXT_JSON,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,
            DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT)
            VALUES(?,'19991231',?,'20261130','01','D',?,3,3,0,1,1,2,-1,1,1,2,'20261130120000')
            """,configuration,id,context);
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1 WHERE RUN_ID=?",id);
        String memo = "x".repeat(2000)+"!";
        record(id,1,"4","[\"2.01\",\""+memo+"\"]","[\"2.00\",null]","[\"memo\",\"Amount\"]");
        record(id,2,"4","[\"2.01\",null]","[\"2.00\",null]","[\"Amount\"]");
        record(id,3,"3","[\"1\",null]",null,"[]");
        record(id,4,"2",null,"[null,null]","[]");
    }
    void record(String id,long seq,String type,String a,String b,String fields) {
        jdbc.update("""
            INSERT INTO %s(RUN_ID,DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON)
            VALUES(?,?,?,?,?,?,'{}')
            """.formatted(runId.equals(id)?"TSS_BCOMP_FD_1":"TSS_BCOMP_FD_2"),id,seq,type,a,b,fields);
    }
    static String id(){return UUID.randomUUID().toString();}
    String path(String archive){return "/api/full-archives/"+archive+"/filters";}
    Map<String,Object> draft(String name,String sql,String action,List<String> fields,List<Integer> bindings){
        return Map.of("name",name,"conditionSql",sql,"action",action,"fields",fields,"enabled",true,"configurationIds",bindings);
    }
    JsonNode postJson(String path,Object body,int status) throws Exception{
        byte[] data=mvc.perform(post(path).contentType("application/json").content(json.writeValueAsBytes(body)))
            .andExpect(status().is(status)).andReturn().getResponse().getContentAsByteArray();
        return json.readTree(data);
    }
    JsonNode apply(String request,List<String> ids,int status) throws Exception {
        return postJson(path(runId),Map.of("requestId",request,"ruleIds",ids),status);
    }
    String create(String name,String sql,String action,List<String> fields) throws Exception{
        return postJson(RULES,draft(name,sql,action,fields,List.of(1)),201).required("ruleId").asText();
    }
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FILTER_"+table+"_NEW",Long.class);}

    private void renameMemoOnFirstRun() {
        jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_NAME='remark' WHERE BCOMP_INDEX=1 AND FIELD_NAME='memo'");
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET QUERY_CONTEXT_JSON=REPLACE(QUERY_CONTEXT_JSON,'memo','remark') WHERE RUN_ID=?",runId);
        jdbc.update("UPDATE TSS_BCOMP_FD_1 SET FIELDS_JSON=REPLACE(FIELDS_JSON,'memo','remark') WHERE RUN_ID=?",runId);
    }

    private JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void renamingOneColumnSkipsOnlyTwoOfTenRulesAndFreezesTheReasons(MetadataDbType dialect) throws Exception {
        setup(dialect);
        var ids=new java.util.ArrayList<String>();
        String condition=create("来源摘要","a.memo IS NOT NULL OR b.memo IS NOT NULL","ROW",List.of());
        String targets=create("两列一起豁免","1=1","FIELD",List.of("memo","Amount"));
        ids.add(condition);
        ids.add(targets);
        ids.add(create("仅原侧","difference_type=3","ROW",List.of()));
        for(int i=0;i<7;i++)ids.add(create("零命中"+i,"a.amount>100","ROW",List.of()));
        renameMemoOnFirstRun();
        var filters=SavedFilters.forDataSource(jdbc.getDataSource(),MetadataSqlDialect.forType(dialect),
            Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai")));
        var current=filters.current(runId,false);
        assertThat(current.state()).isEqualTo("READY");
        assertThat(current.summary().remainingOnlyOriginCount()).isZero();
        assertThat(current.summary().remainingDifferentCount()).isEqualTo(2);
        assertThat(current.summary().fieldCounts()).containsExactlyInAnyOrderEntriesOf(Map.of("Amount",2L,"remark",1L));
        assertThat(current.summary().hitRowCount()).isOne();
        assertThat(current.summary().ruleHits()).hasSize(8).filteredOn(h->h.matchedRows()==0).hasSize(7);
        assertThat(filters.current(runId,false).summary().filterId()).isEqualTo(current.summary().filterId());
        var raw=filters.current(runId,true).summary();
        assertThat(raw.rules()).isEmpty();
        assertThat(raw.remainingOnlyOriginCount()).isOne();
        String request=id();
        var saved=apply(request,ids,201);
        assertThat(saved.required("rules")).hasSize(10);
        assertThat(saved.required("ruleHits")).hasSize(8);
        assertThat(saved.at("/fieldCounts/Amount").asInt()).isEqualTo(2);
        for(var rule:saved.required("rules")) {
            String key=rule.path("ruleId").asText();
            if (key.equals(condition))assertThat(rule.required("invalidReason").asText()).contains("条件","a.memo","b.memo");
            else if (key.equals(targets))assertThat(rule.required("invalidReason").asText()).contains("豁免","memo").doesNotContain("Amount");
            else assertThat(rule.has("invalidReason")).isFalse();
        }
        var edit=new java.util.HashMap<>(draft("来源摘要","a.remark IS NOT NULL","ROW",List.of(),List.of(1)));
        edit.put("version",1);
        mvc.perform(put(RULES+"/"+condition).contentType("application/json").content(json.writeValueAsBytes(edit))).andExpect(status().isOk());
        mvc.perform(delete(RULES+"/"+targets).param("version","1")).andExpect(status().isNoContent());
        var repaired=filters.current(runId,false).summary();
        assertThat(repaired.ruleHits()).hasSize(9);
        assertThat(repaired.remainingDifferentCount()).isOne();
        assertThat(apply(request,ids,201)).isEqualTo(saved);
        assertThat(getJson(RUNS+"/"+saved.required("filterId").asText())).isEqualTo(saved);
        assertThat(getJson(path(runId)+"/latest")).isEqualTo(saved);
    }

    @Test void allInvalidStillKeepsRawDifferencesAndEvaluatesOtherBindings() throws Exception {
        setup(MetadataDbType.GDB);
        var old=draft("摘要","a.memo IS NOT NULL","FIELD",List.of("memo"),List.of(1,2));
        String rule=postJson(RULES,old,201).required("ruleId").asText();
        renameMemoOnFirstRun();
        assertThat(postJson(RULES+"/validate",old,422).path("code").asText()).isEqualTo("FILTER_EXPRESSION_INVALID");
        var batch=postJson(RUNS+"/batch",Map.of("requestId",id(),"runIds",List.of(runId,otherId),"ruleIds",List.of(rule)),200);
        assertThat(batch.path("completedCount").asInt()).isEqualTo(2);
        assertThat(batch.at("/items/0/message").asText()).contains("1","失效");
        var summary=getJson(path(runId)+"/latest");
        assertThat(summary.at("/rules/0/invalidReason").asText()).contains("a.memo","豁免","memo");
        assertThat(summary.required("ruleHits")).isEmpty();
        assertThat(summary.required("hitRowCount").asInt()).isZero();
        assertThat(summary.required("excludedRowCount").asInt()).isZero();
        assertThat(summary.required("remainingDifferentCount").asInt()).isEqualTo(2);
        assertThat(summary.at("/fieldCounts/remark").asInt()).isOne();
        var other=getJson(path(otherId)+"/latest");
        assertThat(other.at("/ruleHits/0/matchedRows").asInt()).isOne();
        assertThat(other.at("/rules/0").has("invalidReason")).isFalse();
        assertThat(getJson(RULES+"/"+rule).required("enabled").asBoolean()).isTrue();
    }

    @Test void typeMismatchIsReportedEvenOnAnEmptyRun() throws Exception {
        setup(MetadataDbType.GDB);
        String rule=create("大额","a.amount>100","ROW",List.of());
        jdbc.update("DELETE FROM TSS_BCOMP_FD_1");
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET QUERY_CONTEXT_JSON=REPLACE(QUERY_CONTEXT_JSON,'\"2\"','\"1\"') WHERE RUN_ID=?",runId);
        var summary=apply(id(),List.of(rule),201);
        assertThat(summary.at("/rules/0/invalidReason").asText()).contains("类型","Amount");
        assertThat(summary.required("ruleHits")).isEmpty();
        assertThat(summary.required("remainingDifferentCount").asInt()).isZero();
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void managementInspectsOnlyTheLatestUsableHeaderPerBindingWithoutFiltering(MetadataDbType dialect) throws Exception {
        setup(dialect);
        String rule=postJson(RULES,draft("共同规则","b.memo IS NULL","ROW",List.of(),List.of(1,2)),201).path("ruleId").asText();
        renameMemoOnFirstRun();
        String checked=RULES+"?checkLatest=true";
        assertThat(getJson(RULES).at("/items/0").has("latestIssues")).isFalse();
        var entry=getJson(checked).at("/items/0");
        assertThat(entry.path("ruleId").asText()).isEqualTo(rule);
        assertThat(entry.path("latestIssues")).hasSize(1);
        assertThat(entry.at("/latestIssues/0/configurationId").asInt()).isOne();
        assertThat(entry.at("/latestIssues/0/runId").asText()).isEqualTo(runId);
        assertThat(entry.at("/latestIssues/0/reason").asText()).contains("b.memo");
        assertThat(getJson(checked+"&configurationId=2").at("/items/0/latestIssues")).isEmpty();

        // At the same second the daily pointer wins over the lexicographically larger run ID.
        archive("zzz",1);
        jdbc.update("""
            INSERT INTO TSS_BCOMP_RESULT_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,
              ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,
              DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT)
            VALUES(1,'19991231',?,'20261130','01','D',3,3,0,1,1,2,-1,1,1,2,'20261130120000')
            """,runId);
        assertThat(getJson(checked).at("/items/0/latestIssues/0/runId").asText()).isEqualTo(runId);
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20261201000100' WHERE RUN_ID='zzz'");
        assertThat(getJson(checked).at("/items/0/latestIssues")).isEmpty();
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=0 WHERE RUN_ID='zzz'");
        assertThat(getJson(checked).at("/items/0/latestIssues")).hasSize(1);
        jdbc.update("UPDATE TSS_BCOMP_FILTER_RULE_NEW SET ENABLED='0'");
        assertThat(getJson(checked).at("/items/0/latestIssues")).isEmpty();
        jdbc.update("UPDATE TSS_BCOMP_FILTER_RULE_NEW SET ENABLED='1'");
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20261124235959' WHERE RUN_ID=?",runId);
        assertThat(getJson(checked).at("/items/0/latestIssues")).isEmpty();
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20261130120000',QUERY_CONTEXT_JSON='{}' WHERE RUN_ID=?",runId);
        assertThat(getJson(checked).at("/items/0/latestIssues")).isEmpty();
        assertThat(count("RUN")).isZero();
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"9",""})
    void corruptComparisonTypesNeverSkipRulesOrPublishVersions(String broken) throws Exception {
        setup(MetadataDbType.GDB);
        String rule=create("金额规则","a.amount>0","ROW",List.of());
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET QUERY_CONTEXT_JSON=REPLACE(QUERY_CONTEXT_JSON,'\"2\"',?) WHERE RUN_ID=?",
            "\""+broken+"\"",runId);
        var managed=getJson(RULES+"?checkLatest=true").at("/items/0/latestIssues");
        assertThat(managed).isEmpty();
        assertThat(apply(id(),List.of(rule),422).path("code").asText()).isEqualTo("ARCHIVE_CONTEXT_UNAVAILABLE");
        var filters=SavedFilters.forDataSource(jdbc.getDataSource(),MetadataSqlDialect.forType(MetadataDbType.GDB),
            Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai")));
        var current=filters.current(runId,false);
        assertThat(current.errorCode()).isEqualTo("ARCHIVE_CONTEXT_UNAVAILABLE");
        assertThat(current.summary()).isNull();
        assertThat(count("RUN")).isZero();
        assertThat(count("HIT")).isZero();
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void longConditionsCoexistWithExistingBindingsAndFrozenVersions(MetadataDbType dialect) throws Exception {
        setup(dialect);
        var oldDraft=draft("原规则","difference_type=3","ROW",List.of(),List.of(1,2));
        String oldId=postJson(RULES,oldDraft,201).required("ruleId").asText();
        var oldRule=getJson(RULES+"/"+oldId);
        var original=apply(id(),List.of(oldId),201);
        assertThat(original.required("excludedRowCount").asLong()).isOne();

        String suffix="' OR difference_type=2";
        String sql="a.memo='"+"账".repeat(65536-"a.memo='".length()-suffix.length())+suffix;
        var longDraft=draft("长条件",sql,"ROW",List.of(),List.of(1));
        assertThat(postJson(RULES+"/validate",longDraft,200).required("valid").asBoolean()).isTrue();
        String newId=postJson(RULES,longDraft,201).required("ruleId").asText();
        assertThat(getJson(RULES+"/"+newId).required("conditionSql").asText()).isEqualTo(sql);
        var combined=apply(id(),List.of(oldId,newId),201);
        assertThat(combined.required("excludedRowCount").asLong()).isEqualTo(2);
        assertThat(combined.required("rules")).extracting(rule->rule.get("conditionSql").asText())
            .containsExactlyInAnyOrder("difference_type=3",sql);
        assertThat(getJson(RULES+"/"+oldId)).isEqualTo(oldRule);

        var oversized=new java.util.HashMap<>(draft("超长",sql+"1","ROW",List.of(),List.of(1)));
        for (String endpoint : List.of(RULES+"/validate",RULES)) {
            var error=postJson(endpoint,oversized,422);
            assertThat(error.path("code").asText()).isEqualTo("FILTER_EXPRESSION_INVALID");
            assertThat(error.path("message").asText()).contains("65536").doesNotContain("账");
        }
        oversized.put("version",1);
        mvc.perform(put(RULES+"/"+oldId).contentType("application/json").content(json.writeValueAsBytes(oversized)))
            .andExpect(status().isUnprocessableEntity());
        assertThat(getJson(RULES+"/"+oldId)).isEqualTo(oldRule);
        assertThat(count("RULE")).isEqualTo(2);

        var edit=new java.util.HashMap<>(oldDraft);
        edit.put("version",1);
        edit.put("conditionSql",sql);
        mvc.perform(put(RULES+"/"+oldId).contentType("application/json").content(json.writeValueAsBytes(edit)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        var edited=getJson(RULES+"/"+oldId);
        assertThat(edited.required("configurationIds")).isEqualTo(oldRule.required("configurationIds"));
        assertThat(edited.required("conditionSql").asText()).isEqualTo(sql);
        assertThat(getJson(RUNS+"/"+original.required("filterId").asText())).isEqualTo(original);
        assertThat(getJson(RUNS+"/"+combined.required("filterId").asText())).isEqualTo(combined);
    }

    @Test void substringRuleFiltersExistingUncroppedArchive() throws Exception {
        setup(MetadataDbType.GAUSSDB);
        var rule = draft("match suffix", "SUBSTRING(a.memo,2001,1)='!'", "ROW", List.of(), List.of(1));
        assertThat(postJson(RULES+"/validate",rule,200).at("/referencedFields/0").asText()).isEqualTo("memo");
        String ruleId = postJson(RULES,rule,201).required("ruleId").asText();
        var summary = apply(id(),List.of(ruleId),201);
        assertThat(summary.required("originalDifferentCount").asLong()).isEqualTo(2);
        assertThat(summary.required("remainingDifferentCount").asLong()).isOne();
        assertThat(summary.required("excludedRowCount").asLong()).isOne();
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void independentRulesDeduplicateAndFreezeExactPartialResults(MetadataDbType dialect) throws Exception {
        setup(dialect);
        String tolerance=create("tolerance","ABS(a.amount-b.amount)<=0.01","FIELD",List.of("amount"));
        String overlap=create("overlap","LENGTH(a.memo)=2001","FIELD",List.of("Amount"));
        String origin=create("one side","origin_exists AND NOT destination_exists","ROW",List.of());
        var selection=List.of(tolerance,overlap,origin);
        String req=id();
        var summary=apply(req,selection,201);
        String filter=summary.required("filterId").asText();
        assertThat(summary.required("originalOnlyOriginCount").asLong()).isEqualTo(1);
        assertThat(summary.required("remainingOnlyOriginCount").asLong()).isZero();
        assertThat(summary.required("remainingOnlyDestinationCount").asLong()).isOne();
        assertThat(summary.required("remainingDifferentCount").asLong()).isOne();
        assertThat(summary.required("hitRowCount").asLong()).isEqualTo(3);
        assertThat(summary.required("excludedRowCount").asLong()).isEqualTo(2);
        assertThat(summary.required("fieldCounts").toString()).isEqualTo("{\"memo\":1}");
        assertThat(summary.required("ruleHits")).extracting(n->n.get("matchedRows").asLong()).containsExactlyInAnyOrder(1L,2L,1L);
        assertThat(count("DETAIL")).isEqualTo(4);
        assertThat(count("HIT")).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT REMAINING_FIELDS_JSON FROM TSS_BCOMP_FILTER_DETAIL_NEW WHERE DIFF_NO=1",String.class)).isEqualTo("[\"memo\"]");
        String expectedPattern=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("[\"memo\"]".getBytes(StandardCharsets.UTF_8)));
        assertThat(jdbc.queryForObject("SELECT PATTERN_ID FROM TSS_BCOMP_FILTER_PATTERN_NEW",String.class)).isEqualTo(expectedPattern);
        assertThat(jdbc.queryForObject("SELECT FIELDS_JSON FROM TSS_BCOMP_FD_1 WHERE RUN_ID=? AND DIFF_NO=1",String.class,runId)).isEqualTo("[\"memo\",\"Amount\"]");
        var update=new java.util.HashMap<>(draft("changed","1=2","FIELD",List.of("Amount"),List.of(1,2)));
        update.put("version",1);
        mvc.perform(put(RULES+"/"+tolerance).contentType("application/json").content(json.writeValueAsBytes(update)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(put(RULES+"/"+tolerance).contentType("application/json").content(json.writeValueAsBytes(update)))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RULE_VERSION_CONFLICT"));
        var next=apply(id(),List.of(tolerance),201);
        mvc.perform(delete(RULES+"/"+tolerance).param("version","2")).andExpect(status().isNoContent());
        assertThat(apply(req,List.of(origin,overlap,tolerance),201)).isEqualTo(summary);
        assertThat(apply(req,List.of(origin),409).get("code").asText()).isEqualTo("FILTER_REQUEST_CONFLICT");
        mvc.perform(get(path(runId)+"/latest")).andExpect(status().isOk()).andExpect(jsonPath("$.filterId").value(next.get("filterId").asText()));
        mvc.perform(get(RUNS+"/"+filter)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("COMPLETE"));
        mvc.perform(get(path(runId)).param("size","1")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void bindingValidationAndRollbackAcrossChunks(MetadataDbType dialect) throws Exception {
        setup(dialect);
        var draft=draft("check","a.amount>=0","FIELD",List.of("Amount"),List.of(1,2));
        assertThat(postJson(RULES+"/validate",draft,200).required("referencedFields").get(0).asText()).isEqualTo("Amount");
        jdbc.update("DELETE FROM TSS_BCOMP_FIELD_NEW WHERE BCOMP_INDEX=2 AND FIELD_NAME='Amount'");
        assertThat(postJson(RULES,draft,422).required("code").asText()).isEqualTo("FILTER_EXPRESSION_INVALID");
        String rule=create("evaluate","CASE WHEN difference_type=2 THEN 1/0 ELSE 1 END=1","ROW",List.of());
        // Insert plenty of early rows so failure occurs after earlier page writes.
        jdbc.update("UPDATE TSS_BCOMP_FD_1 SET DIFF_NO=1000 WHERE RUN_ID=? AND DIFF_NO=4",runId);
        for(int i=5;i<=300;i++)record(runId,i,"3","[\"1\",null]",null,"[]");
        assertThat(apply(id(),List.of(rule),422).get("code").asText()).isEqualTo("FILTER_EVALUATION_FAILED");
        for(String table:List.of("RUN","DETAIL","HIT","PATTERN"))assertThat(count(table)).isZero();
        mvc.perform(get(path(runId)+"/latest")).andExpect(status().isNotFound());
        jdbc.update("UPDATE TSS_BCOMP_FD_1 SET ORIGIN_ROW_JSON='[100,null]' WHERE RUN_ID=? AND DIFF_NO=1",runId);
        assertThat(apply(id(),List.of(rule),422).get("code").asText()).isEqualTo("ARCHIVE_ROW_INVALID");
    }

    @Test void batchPartialResultsAndReplayAfterDeletion() throws Exception {
        setup(MetadataDbType.GDB);
        String rule=create("text","1=1","FIELD",List.of("memo"));
        Map<String,Object> batch=Map.of("requestId",id(),"runIds",List.of(runId,otherId,missing),"ruleIds",List.of(rule));
        var result=postJson(RUNS+"/batch",batch,200);
        assertThat(result.get("items")).extracting(n->n.get("status").asText()).containsExactly("COMPLETE","SKIPPED","FAILED");
        assertThat(result.get("completedCount").asInt()).isOne();
        assertThat(result.get("skippedCount").asInt()).isOne();
        assertThat(result.get("failedCount").asInt()).isOne();
        mvc.perform(delete(RULES+"/"+rule).param("version","1")).andExpect(status().isNoContent());
        var replay=postJson(RUNS+"/batch",batch,200);
        assertThat(replay.get("items").get(0)).isEqualTo(result.get("items").get(0));
        assertThat(replay.at("/items/1/status").asText()).isEqualTo("SKIPPED");
        var changed=new java.util.HashMap<>(batch);
        changed.put("runIds",List.of(otherId));
        assertThat(postJson(RUNS+"/batch",changed,409).get("code").asText()).isEqualTo("FILTER_REQUEST_CONFLICT");
        assertThat(count("RUN")).isOne();
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20261124235959' WHERE RUN_ID=?",runId);
        mvc.perform(get(path(runId)+"/latest")).andExpect(status().isGone());
        mvc.perform(get(RUNS+"/"+result.at("/items/0/filterId").asText())).andExpect(status().isGone());
        assertThat(apply(id(),List.of(rule),410).get("code").asText()).isEqualTo("ARCHIVE_EXPIRED");
    }

    @Test void fieldEligibilityBindingAndDisabledStateAreCheckedAgainstFrozenRun() throws Exception {
        setup(MetadataDbType.GDB);
        String rule=create("valid on row 1 only","1=CASE WHEN difference_type=4 AND b.amount=2 THEN 1 ELSE 1/0 END","FIELD",List.of("memo"));
        var summary=apply(id(),List.of(rule),201);
        assertThat(summary.get("hitRowCount").asLong()).isOne();
        assertThat(summary.get("excludedRowCount").asLong()).isZero();
        assertThat(postJson(path(otherId),Map.of("requestId",id(),"ruleIds",List.of(rule)),422).get("code").asText())
            .isEqualTo("FILTER_RULE_NOT_APPLICABLE");
        jdbc.update("UPDATE TSS_BCOMP_FILTER_RULE_NEW SET ENABLED='0', VERSION=2 WHERE RULE_ID=?",rule);
        assertThat(apply(id(),List.of(rule),422).get("code").asText()).isEqualTo("FILTER_RULE_DISABLED");
        mvc.perform(get(RULES).param("configurationId","1")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get(RULES).param("configurationId","2")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(delete(RULES+"/"+rule).param("version","1")).andExpect(status().isConflict());
        jdbc.update("UPDATE TSS_BCOMP_FILTER_RULE_NEW SET ENABLED='1' WHERE RULE_ID=?",rule);
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET QUERY_CONTEXT_JSON='{}' WHERE RUN_ID=?",runId);
        assertThat(apply(id(),List.of(rule),422).get("code").asText()).isEqualTo("ARCHIVE_CONTEXT_UNAVAILABLE");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void differentConcurrentSubmissionsCannotReserveTheSameRequestIdOnDisjointArchives(boolean mixedEndpoints) throws Exception {
        setup(MetadataDbType.GAUSSDB);
        String rule=postJson(RULES,draft("both","1=1","ROW",List.of(),List.of(1,2)),201).get("ruleId").asText();
        String request=id();
        var executor=Executors.newFixedThreadPool(2);
        try(var gate=jdbc.getDataSource().getConnection()) {
            gate.setAutoCommit(false);
            try(var stmt=gate.prepareStatement("SELECT RUN_ID FROM TSS_BCOMP_FULL_ARCHIVE_NEW FOR UPDATE"); var rows=stmt.executeQuery()) {
                while(rows.next()) assertThat(rows.getString(1)).isIn(runId,otherId);
            }
            var calls=new java.util.ArrayList<Future<Integer>>();
            for(String target:List.of(runId,otherId)) calls.add(executor.submit(()->{
                boolean single=mixedEndpoints && target.equals(runId);
                var payload=single ? Map.of("requestId",request,"ruleIds",List.of(rule))
                    : Map.of("requestId",request,"runIds",List.of(target),"ruleIds",List.of(rule));
                return mvc.perform(post(single ? path(target) : RUNS+"/batch").contentType("application/json").content(json.writeValueAsBytes(payload)))
                    .andReturn().getResponse().getStatus();
            }));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_STATE='BLOCKED'",Integer.class)<2) {
                if(System.nanoTime()>deadline)throw new AssertionError("Both submissions must reach their archive lock");
                Thread.sleep(10);
            }
            gate.commit();
            int first=calls.get(0).get(10,TimeUnit.SECONDS), second=calls.get(1).get(10,TimeUnit.SECONDS);
            if (first==409) assertThat(second).isEqualTo(200);
            else { assertThat(first).isEqualTo(mixedEndpoints ? 201 : 200); assertThat(second).isEqualTo(409); }
            assertThat(count("RUN")).isOne();
        } finally {executor.shutdownNow();}
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void completedRequestIdsConflictAcrossEndpointsInEitherOrder(boolean batchFirst) throws Exception {
        setup(MetadataDbType.GDB);
        String rule=create("same id","1=1","ROW",List.of()), request=id();
        var selection=List.of(rule);
        var batch=Map.of("requestId",request,"runIds",List.of(runId,otherId),"ruleIds",selection);
        JsonNode rejected;
        if(batchFirst) {
            postJson(RUNS+"/batch",batch,200);
            rejected=apply(request,selection,409);
        } else {
            apply(request,selection,201);
            rejected=postJson(RUNS+"/batch",batch,409);
        }
        assertThat(rejected.get("code").asText()).isEqualTo("FILTER_REQUEST_CONFLICT");
        assertThat(count("RUN")).isOne();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"1.9","1.0","\"1\"","true","9223372036854775808"})
    void configurationAndVersionMustBePositiveJsonIntegerLiterals(String literal) throws Exception {
        setup(MetadataDbType.GDB);
        var valid=draft("precise","1=1","ROW",List.of(),List.of(1));
        String rule=postJson(RULES,valid,201).get("ruleId").asText();
        var change=new java.util.HashMap<String,Object>(valid);
        change.put("name","should not save");
        change.put("version",json.readTree(literal));
        mvc.perform(put(RULES+"/"+rule).contentType("application/json").content(json.writeValueAsBytes(change)))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER_RULE"));
        change.remove("version");
        change.put("configurationIds",List.of(json.readTree(literal)));
        assertThat(postJson(RULES,change,400).get("code").asText()).isEqualTo("INVALID_FILTER_RULE");
        assertThat(count("RULE")).isOne();
        mvc.perform(get(RULES+"/"+rule)).andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.name").value("precise"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void cleanupAndReuseNeverRedirectAnOldVersionLink(boolean batch) throws Exception {
        setup(MetadataDbType.GDB);
        String request=id();
        String rule=postJson(RULES,draft("both","1=1","ROW",List.of(),List.of(1,2)),201).get("ruleId").asText();
        var payload=Map.of("requestId",request,"ruleIds",List.of(rule));
        String oldId=batch
            ? postJson(RUNS+"/batch",Map.of("requestId",request,"runIds",List.of(runId),"ruleIds",List.of(rule)),200).at("/items/0/filterId").asText()
            : postJson(path(runId),payload,201).get("filterId").asText();
        jdbc.update("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",runId);
        mvc.perform(get(RUNS+"/"+oldId)).andExpect(status().isNotFound());
        String newId=batch
            ? postJson(RUNS+"/batch",Map.of("requestId",request,"runIds",List.of(otherId),"ruleIds",List.of(rule)),200).at("/items/0/filterId").asText()
            : postJson(path(otherId),payload,201).get("filterId").asText();
        assertThat(newId).isNotEqualTo(oldId);
        mvc.perform(get(RUNS+"/"+oldId)).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("FILTER_NOT_FOUND"));
        mvc.perform(get(RUNS+"/"+newId)).andExpect(status().isOk()).andExpect(jsonPath("$.archiveRunId").value(otherId));
    }

    @Test void survivingBatchItemsKeepTheirRequestIdentityAfterFirstArchiveCleanup() throws Exception {
        setup(MetadataDbType.GAUSSDB);
        String request=id();
        String rule=postJson(RULES,draft("both","1=1","ROW",List.of(),List.of(1,2)),201).get("ruleId").asText();
        var batch=Map.of("requestId",request,"runIds",List.of(runId,otherId),"ruleIds",List.of(rule));
        var initial=postJson(RUNS+"/batch",batch,200);
        assertThat(initial.get("completedCount").asLong()).isEqualTo(2);
        jdbc.update("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",runId);
        mvc.perform(delete(RULES+"/"+rule).param("version","1")).andExpect(status().isNoContent());
        var retry=postJson(RUNS+"/batch",batch,200);
        assertThat(retry.at("/items/1")).isEqualTo(initial.at("/items/1"));
        assertThat(retry.at("/items/0/errorCode").asText()).isEqualTo("ARCHIVE_NOT_FOUND");
        assertThat(postJson(path(otherId),Map.of("requestId",request,"ruleIds",List.of(rule)),409).get("code").asText())
            .isEqualTo("FILTER_REQUEST_CONFLICT");
        assertThat(count("RUN")).isOne();
    }

    @Test void malformedFilterRequestsReturnClientErrors() throws Exception {
        setup(MetadataDbType.GDB);
        mvc.perform(post(RULES).contentType("application/json").content("{"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER_RULE"));
        mvc.perform(get(path(runId)).param("page","bad"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER_REQUEST"));
    }

    @Test void concurrentSameRequestPublishesOneVersion() throws Exception {
        setup(MetadataDbType.GAUSSDB);
        String rule=create("one","1=1","ROW",List.of()), request=id();
        var start=new CountDownLatch(1);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> call=()->{start.await();return apply(request,List.of(rule),201);};
            var a=pool.submit(call);var b=pool.submit(call);start.countDown();
            assertThat(a.get(10,TimeUnit.SECONDS)).isEqualTo(b.get(10,TimeUnit.SECONDS));
            assertThat(count("RUN")).isOne();
        } finally { pool.shutdownNow(); }
    }
}
