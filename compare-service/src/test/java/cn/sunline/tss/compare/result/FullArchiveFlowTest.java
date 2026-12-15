package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.metadata.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;
import javax.sql.DataSource;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Actual rule beans and archive controllers sharing one metadata database, without mock HTTP responses. */
class FullArchiveFlowTest {
    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void ruleApplicationFlowsIntoDetailsPatternsFrozenVersionsAndExcel(MetadataDbType type) throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(type==MetadataDbType.GDB?"MySQL":"PostgreSQL")+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(ds);
        var jdbc=new JdbcTemplate(ds);var json=new ObjectMapper();var dialect=MetadataSqlDialect.forType(type);
        try(var beans=new AnnotationConfigApplicationContext()) {
            beans.registerBean(DataSource.class,()->ds);beans.registerBean(ObjectMapper.class,()->json);beans.registerBean(MetadataSqlDialect.class,()->dialect);
            beans.scan("cn.sunline.tss.compare.filter");beans.refresh();
            var controllers=new ArrayList<>(beans.getBeansWithAnnotation(RestController.class).values());
            controllers.add(new FullArchiveController(new FullArchiveRepository(ds,json,dialect),null,json));
            controllers.add(new DailyResultController(new DailyResultRepository(ds,json,dialect)));
            MockMvc mvc=MockMvcBuilders.standaloneSetup(controllers.toArray()).setControllerAdvice(new ApiExceptionHandler()).build();
            jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_SAMPLE_LIMIT) VALUES(1,'2',-1)");
            jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE) VALUES(1,'id','1'),(1,'amount','2'),(1,'name','1')");
            String context="{\"version\":1,\"fields\":[{\"name\":\"id\",\"comparisonType\":\"1\"},{\"name\":\"amount\",\"comparisonType\":\"2\"},{\"name\":\"name\",\"comparisonType\":\"1\"}]}";
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,QUERY_CONTEXT_JSON,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT) VALUES(1,'19991231','flow','20261201','b','D',?,3,2,0,1,0,2,-1,1,0,2,?)",context,LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
            try(var connection=ds.getConnection()) {
                cn.sunline.tss.compare.storage.FullSampleTables.ensure(connection,1);
            }
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1 WHERE RUN_ID='flow'");
            String detail="{\"fields\":[{\"name\":\"amount\",\"originValue\":\"1\",\"destinationValue\":\"1.1\"},{\"name\":\"name\",\"originValue\":\"A\",\"destinationValue\":\"B\"}]}";
            for(int i=1;i<=3;i++)jdbc.update("INSERT INTO TSS_BCOMP_FD_1(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON,PATTERN_ID) VALUES('flow',?,?,?,?,?,?,?,?)",
                i,i==3?"3":"4","key"+i,"[\"k\",\"1\",\"A\"]",i==3?null:"[\"k\",\"1.1\",\"B\"]",i==1?"[\"amount\",\"name\"]":i==2?"[\"amount\"]":"[]",detail,(i==1?"a":"b").repeat(64));
            var draft=Map.of("name","tolerance","conditionSql","ABS(a.amount-b.amount)<=0.1","action","FIELD","fields",List.of("amount"),"enabled",true,"configurationIds",List.of(1));
            String rule=json.readTree(mvc.perform(post("/api/difference-rules").contentType("application/json").content(json.writeValueAsBytes(draft))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("ruleId").asText();
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET ORIGIN_COUNT=45,DESTINATION_COUNT=44,DIFFERENT_COUNT=44 WHERE RUN_ID='flow'");
            publishDaily(jdbc);
            mvc.perform(get("/api/results").param("date","19991231").param("summaryOnly","true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.results.items[0].current.state").value("DEFERRED"))
                .andExpect(jsonPath("$.results.items[0].current.runId").value("flow"));
            jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET FULL_ARCHIVE_VERSION=1 WHERE RUN_ID='flow'");
            mvc.perform(get("/api/results/1/19991231").param("summaryOnly","true")).andExpect(status().isOk())
                .andExpect(jsonPath("$.originCount").value(45)).andExpect(jsonPath("$.current.state").value("DEFERRED"))
                .andExpect(jsonPath("$.current.summary").doesNotExist());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FILTER_RUN_NEW",Long.class)).isZero();
            String currentPath="/api/full-archives/flow/current";
            var current=json.readTree(mvc.perform(get(currentPath)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("READY")).andExpect(jsonPath("$.summary.originalDifferentCount").value(2))
                .andExpect(jsonPath("$.summary.remainingDifferentCount").value(1))
                .andExpect(jsonPath("$.ignoreSqlAllowed").value(true)).andReturn().getResponse().getContentAsByteArray());
            mvc.perform(get(currentPath)).andExpect(jsonPath("$.summary.filterId").value(current.at("/summary/filterId").asText()));
            String zero=json.readTree(mvc.perform(get(currentPath).param("original","true"))
                .andExpect(jsonPath("$.summary.remainingDifferentCount").value(2)).andReturn().getResponse().getContentAsByteArray())
                .at("/summary/filterId").asText();
            checkArchiveWorkbook(mvc,"original","true","专表原始差异（零规则）");
            checkArchiveWorkbook(mvc,"filterId",zero,"专表原始差异（零规则）");
            checkArchiveWorkbook(mvc,"filterId",current.at("/summary/filterId").asText(),"所选规则剩余差异");
            String selected=current.at("/summary/filterId").asText();
            verifyDaily(mvc,jdbc,selected,current.path("revision").asText());
            verifyInvalidRuleReports(mvc,jdbc,json);
            mvc.perform(get("/api/results/1/19991231/differences").param("version","flow").param("type","4")
                .param("filterId",zero).param("page","1").param("size","1").param("afterDiffNo","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items[0].sampleNo").value(2));
            String remainingPattern=json.readTree(mvc.perform(get("/api/full-archives/flow/field-patterns").param("filterId",selected))
                .andReturn().getResponse().getContentAsByteArray()).get(0).path("patternId").asText();
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",selected)
                .param("patternId",remainingPattern).param("size","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sampleNo").value(1))
                .andExpect(jsonPath("$.items[0].detail.fields.length()").value(1))
                .andExpect(jsonPath("$.items[0].detail.fields[0].name").value("name"));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",selected)
                .param("patternId",remainingPattern).param("page","1").param("size","1").param("afterDiffNo","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items.length()").value(0));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",selected)
                .param("view","excluded").param("page","1").param("size","1").param("afterDiffNo","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].sampleNo").value(2));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",selected)
                .param("view","excluded").param("patternId","b".repeat(64)).param("size","1").param("afterDiffNo","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].sampleNo").value(2));
            var summary=json.readTree(mvc.perform(post("/api/full-archives/flow/filters").contentType("application/json").content(json.writeValueAsBytes(Map.of("requestId","flow-request","ruleIds",List.of(rule))))).andExpect(status().isCreated()).andExpect(jsonPath("$.remainingDifferentCount").value(1)).andExpect(jsonPath("$.excludedRowCount").value(1)).andReturn().getResponse().getContentAsByteArray());
            String filter=summary.path("filterId").asText();
            mvc.perform(get("/api/full-archives/flow/filters")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].filterId").value(filter));
            mvc.perform(get("/api/difference-filter-runs/"+selected)).andExpect(status().isOk())
                .andExpect(jsonPath("$.filterId").value(selected));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",filter)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].detail.fields[0].name").value("name"));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",filter).param("view","excluded")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
            mvc.perform(get("/api/full-archives/flow/field-patterns").param("filterId",filter)).andExpect(status().isOk()).andExpect(jsonPath("$[0].fields[0]").value("name"));
            mvc.perform(delete("/api/difference-rules/"+rule).param("version","1")).andExpect(status().isNoContent());
            mvc.perform(get(currentPath)).andExpect(jsonPath("$.summary.remainingDifferentCount").value(2));
            mvc.perform(get("/api/results/1/19991231/differences").param("version","flow").param("type","4").param("filterId",selected))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.summary.current.summary.filterId").value(selected));
            mvc.perform(get("/api/full-archives/flow/filters/latest")).andExpect(status().isOk()).andExpect(jsonPath("$.filterId").value(filter));
            byte[] excel=mvc.perform(get("/api/full-archives/flow/filter-export").param("filterId",filter)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(excel))){assertThat(book.getSheet("规则命中").getRow(1).getCell(0).getStringCellValue()).isEqualTo("tolerance");assertThat(book.getSheet("规则命中").getRow(1).getCell(4).getNumericCellValue()).isEqualTo(2);}
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
            var invalid=new HashMap<>(draft);
            invalid.put("conditionSql","1/0=1");
            mvc.perform(post("/api/difference-rules").contentType("application/json").content(json.writeValueAsBytes(invalid))).andExpect(status().isCreated());
            mvc.perform(get(currentPath)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("FAILED"))
                .andExpect(jsonPath("$.errorCode").value("FILTER_EVALUATION_FAILED")).andExpect(jsonPath("$.summary").doesNotExist());
            mvc.perform(get(currentPath).param("original","true")).andExpect(jsonPath("$.summary.originalDifferentCount").value(2));
            mvc.perform(get("/api/results/export").param("date","19991231")).andExpect(status().isUnprocessableEntity());
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20000101000000'");
            mvc.perform(get("/api/full-archives/flow")).andExpect(status().isGone());
            mvc.perform(get("/api/difference-filter-runs/"+filter)).andExpect(status().isGone());
        }
    }

    private static void verifyInvalidRuleReports(MockMvc mvc,JdbcTemplate jdbc,ObjectMapper json) throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE) VALUES(1,'old_note','1')");
        var ids=new ArrayList<String>();
        for (String name:List.of("旧摘要","未达阈值")) {
            var draft=Map.of("name",name,"conditionSql",name.equals("旧摘要")?"a.old_note IS NOT NULL":"a.amount>100",
                "action","ROW","fields",List.of(),"enabled",true,"configurationIds",List.of(1));
            ids.add(json.readTree(mvc.perform(post("/api/difference-rules").contentType("application/json")
                .content(json.writeValueAsBytes(draft))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("ruleId").asText());
        }
        jdbc.update("DELETE FROM TSS_BCOMP_FIELD_NEW WHERE FIELD_NAME='old_note'");
        var current=json.readTree(mvc.perform(get("/api/full-archives/flow/current")).andExpect(status().isOk())
            .andExpect(jsonPath("$.summary.remainingDifferentCount").value(1)).andReturn().getResponse().getContentAsByteArray()).path("summary");
        String filter=current.required("filterId").asText();
        String reason=current.findValue("invalidReason").asText();
        assertThat(reason).contains("a.old_note");
        for(String mode:List.of("original","current")) {
            var bytes=mvc.perform(get("/api/results/export").param("date","19991231").param("mode",mode))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
                var warnings=book.getSheet("失效规则");
                if (mode.equals("original")) {
                    assertThat(warnings).isNull();
                    assertThat(book.getSheet("表明细").getRow(1).getCell(7).getNumericCellValue()).isEqualTo(2);
                } else {
                    assertThat(warnings).isNotNull();
                    assertThat(warnings.getPhysicalNumberOfRows()).isEqualTo(2);
                    var row=warnings.getRow(1);
                    assertThat(row.getCell(0).toString()).isEqualTo("1");
                    assertThat(row.getCell(1).toString()).isEqualTo("same source");
                    assertThat(row.getCell(3).toString()).isEqualTo("flow");
                    assertThat(row.getCell(4).toString()).isEqualTo(filter);
                    assertThat(row.getCell(5).toString()).isEqualTo("旧摘要");
                    assertThat(row.getCell(7).toString()).isEqualTo(reason);
                    assertThat(book.getSheet("统计口径").getRow(1).getCell(2).toString()).contains("跳过","1");
                    assertThat(book.getSheet("表明细").getRow(1).getCell(7).getNumericCellValue()).isEqualTo(1);
                }
            }
        }
        for (String id:ids)mvc.perform(delete("/api/difference-rules/"+id).param("version","1")).andExpect(status().isNoContent());
        var bytes=mvc.perform(get("/api/full-archives/flow/filter-export").param("filterId",filter))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
            var rows=new HashMap<String,org.apache.poi.ss.usermodel.Row>();
            for(var row:book.getSheet("规则命中"))rows.put(row.getCell(0).toString(),row);
            assertThat(rows.get("旧摘要").getCell(4).toString()).isEqualTo("—");
            assertThat(rows.get("旧摘要").getCell(5).toString()).isEqualTo("规则失效");
            assertThat(rows.get("旧摘要").getCell(6).toString()).isEqualTo(reason);
            assertThat(rows.get("未达阈值").getCell(4).getNumericCellValue()).isZero();
            assertThat(rows.get("未达阈值").getCell(5).toString()).isEqualTo("未命中");
            assertThat(rows.get("tolerance").getCell(4).getNumericCellValue()).isEqualTo(2);
            assertThat(rows.get("tolerance").getCell(5).toString()).isEqualTo("已命中");
        }
    }

    private static void checkArchiveWorkbook(MockMvc mvc,String parameter,String value,String basis) throws Exception {
        var bytes=mvc.perform(get("/api/full-archives/flow/filter-export").param(parameter,value))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
            var labels=new HashMap<String,String>();
            for(var row:book.getSheet("统计"))labels.put(row.getCell(0).getStringCellValue(),row.getCell(1).toString());
            assertThat(labels).containsEntry("统计口径",basis)
                .containsEntry("原侧总量（核对时快照）","45.0").containsEntry("目标侧总量（核对时快照）","44.0")
                .containsEntry("原始匹配量（核对时快照）","0.0");
        }
    }

    private static void publishDaily(JdbcTemplate jdbc) {
        String columns="BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,"
            +"ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT";
        jdbc.update("INSERT INTO TSS_BCOMP_RESULT_NEW("+columns+") SELECT "+columns+" FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='flow'");
        jdbc.update("""
            UPDATE TSS_BCOMP_RESULT_NEW SET FIELD_COUNTS_VERSION=1,FIELD_COUNTS_SIZE=99,
            CONFIGURATION_NAME='same source',ORIGIN_DATABASE_NAME='A',DESTINATION_DATABASE_NAME='B'
            """);
    }
    private static void verifyDaily(MockMvc mvc,JdbcTemplate jdbc,String selected,String revision) throws Exception {
        mvc.perform(get("/api/results").param("date","19991231")).andExpect(status().isOk())
            .andExpect(jsonPath("$.results.items[0].current.summary.filterId").value(selected));
        mvc.perform(get("/api/results/1/19991231")).andExpect(status().isOk())
            .andExpect(jsonPath("$.originCount").value(45)).andExpect(jsonPath("$.current.summary.remainingDifferentCount").value(1));
        mvc.perform(get("/api/results/1/19991231/field-patterns").param("version","flow").param("filterId",selected))
            .andExpect(jsonPath("$[0].fields[0]").value("name"));
        jdbc.execute("DROP TABLE TSS_BCOMP_FIELD_COUNT_NEW");
        jdbc.execute("DROP TABLE TSS_BCOMP_FIELD_DIFF_NEW");
        for(String mode:List.of("current","original")) {
            byte[] bytes=mvc.perform(get("/api/results/export").param("date","19991231").param("mode",mode))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
                boolean active="current".equals(mode);
                assertThat(book.getSheet("领域汇总").getRow(1).getCell(5).getNumericCellValue()).isEqualTo(active?1:2);
                assertThat(book.getSheet("表明细").getRow(1).getCell(7).getNumericCellValue()).isEqualTo(active?1:2);
                var audit=book.getSheet("统计口径").getRow(1);
                assertThat(audit.getCell(1).getStringCellValue()).isEqualTo("flow");
                if(active) {
                    assertThat(audit.getCell(3).getStringCellValue()).isEqualTo(revision);
                    assertThat(audit.getCell(4).getStringCellValue()).isEqualTo(selected);
                    assertThat(book.getSheet("表字段明细").getRow(1).getCell(3).getStringCellValue()).isEqualTo("name");
                }
            }
        }
    }
}
