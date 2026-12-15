package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiExceptionHandler;
import cn.sunline.tss.compare.metadata.*;
import cn.sunline.tss.compare.storage.FullSampleTables;
import com.fasterxml.jackson.databind.*;
import java.io.ByteArrayInputStream;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.sql.DataSource;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DuplicateKeysApiTest {
    private final ObjectMapper json=new ObjectMapper();
    private static final String DATE="20261205",RUN="dup-v1";
    private static final String DAILY="/api/results/1/"+DATE,ARCHIVE="/api/full-archives/"+RUN;
    private static final String HEADER="(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CONFIGURATION_NAME,"
        +"ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_NAME,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,"
        +"DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,DUPLICATE_ORIGIN_COUNT,DUPLICATE_DESTINATION_COUNT,"
        +"DUPLICATE_SAMPLES,PUBLISHED_AT,QUERY_CONTEXT_JSON)";
    private final String published=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
    private DataSource ds;
    private JdbcTemplate jdbc;
    private MetadataSqlDialect dialect;

    private void setup(MetadataDbType type) {
        ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(type==MetadataDbType.GDB?"MySQL":"PostgreSQL")
            +";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(ds);
        jdbc=new JdbcTemplate(ds);dialect=MetadataSqlDialect.forType(type);
    }
    private void header(String table,int limit,int samples) {
        String context="{\"version\":1,\"fields\":[{\"name\":\"id\",\"comparisonType\":\"1\"},{\"name\":\"v\",\"comparisonType\":\"1\"}]}";
        jdbc.update("INSERT INTO "+table+HEADER+" VALUES(1,?,?,?,'b','D','配置','原库','目标库',3,2,0,0,0,0,?,0,0,0,3,2,?,?,?)",
            DATE,RUN,DATE,limit,samples,published,context);
    }
    private void add(boolean full,long no,String key,boolean origin,long left,long right,String value) throws Exception {
        String side=origin?"origin":"destination",marker=origin?"DUP_ORIGIN":"DUP_DESTINATION";
        String identity=json.writeValueAsString(List.of(key));
        var field=json.createObjectNode().put("name","v").put("label","金额");
        field.put(side+"Value",value);
        var detail=Map.of("duplicateSide",side,"duplicateOriginCount",left,"duplicateDestinationCount",right,
            "keys",List.of(Map.of("name","id","label","编号","value",key)),"fields",List.of(field));
        if(full){
            String raw=json.writeValueAsString(Arrays.asList(key,value));
            jdbc.update("INSERT INTO TSS_BCOMP_FD_1(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON,PATTERN_ID)"
                +" VALUES(?,?,'5',?,?,?,'[]',?,?)",RUN,no,identity,origin?raw:null,origin?null:raw,json.writeValueAsString(detail),marker);
        }else jdbc.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,RESULT_DATE,SAMPLE_NO,LINE_RESULT,COMP_INDEX_STR,DETAIL_JSON,PATTERN_ID)"
            +" VALUES(1,?,?,'5',?,?,?)",DATE,no,identity,json.writeValueAsString(detail),marker);
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void finiteSamplesKeepEntireGroupCountsIndependentSidePagesAndExpiry(MetadataDbType type) throws Exception {
        setup(type);header("TSS_BCOMP_RESULT_NEW",3,3);
        if(type==MetadataDbType.GDB)jdbc.execute("ALTER TABLE TSS_BCOMP_DTL_NEW ALTER COLUMN COMP_INDEX_STR VARCHAR_IGNORECASE(1000)");
        add(false,1,"a",true,2,1,null);add(false,2,"A",false,1,2,"A");add(false,3,"a",true,2,1,null);
        // The other retained key has two originals on its destination side.
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET DESTINATION_COUNT=3,DUPLICATE_DESTINATION_COUNT=3");
        var repo=new DailyResultRepository(ds,json,dialect);
        var mvc=MockMvcBuilders.standaloneSetup(new DailyResultController(repo)).setControllerAdvice(new ApiExceptionHandler()).build();
        var request=get(DAILY+"/duplicate-keys").param("version",RUN).param("size","1");
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].keyRef").value(1)).andExpect(jsonPath("$.items[0].duplicateDestinationCount").value(1))
            .andExpect(jsonPath("$.items[0].originSamples").value(2)).andExpect(jsonPath("$.items[0].destinationSamples").value(0));
        mvc.perform(get(DAILY+"/duplicate-keys/1").param("version",RUN).param("originPage","1").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.origin.items[0].sampleNo").value(3))
            .andExpect(jsonPath("$.destination.total").value(0)).andExpect(jsonPath("$.group.keys[0].value").value("a"));
        mvc.perform(get(DAILY+"/duplicate-keys/3").param("version",RUN)).andExpect(status().isNotFound());
        mvc.perform(get(DAILY+"/duplicate-keys").param("version","stale")).andExpect(status().isConflict());
        mvc.perform(get(DAILY+"/differences").param("version",RUN).param("type","5"))
            .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.summary.duplicateCount").value(6));
        var bytes=mvc.perform(get("/api/results/export").param("date",DATE).param("includeDuplicateSamples","true")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))){
            assertThat(book.getSheet("领域汇总").getRow(1).getCell(6).getNumericCellValue()).isEqualTo(6);
            assertThat(book.getSheet("表明细").getRow(1).getCell(11).getNumericCellValue()).isEqualTo(6);
            var duplicates=book.getSheet("比对键重复");assertThat(duplicates.getPhysicalNumberOfRows()).isEqualTo(6);
            int nulls=0;
            for(var row:duplicates)if(row.getCell(13)!=null && row.getCell(13).toString().equals("SQL NULL"))nulls++;
            assertThat(nulls).isEqualTo(2);
        }
        jdbc.update("UPDATE TSS_BCOMP_DTL_NEW SET DETAIL_JSON='invalid JSON' WHERE SAMPLE_NO=1");
        byte[] defaultExport=mvc.perform(get("/api/results/export").param("date",DATE))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(defaultExport))) {
            assertThat(book.getSheet("比对键重复")).isNull();
            assertThat(book.getSheet("表明细").getRow(1).getCell(11).getNumericCellValue()).isEqualTo(6);
        }
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAIL_LIMIT=0,DUPLICATE_SAMPLES=0");
        jdbc.update("DELETE FROM TSS_BCOMP_DTL_NEW");
        mvc.perform(get(DAILY)).andExpect(jsonPath("$.duplicateCount").value(6)).andExpect(jsonPath("$.duplicateSamples").value(0));
        mvc.perform(get(DAILY+"/duplicate-keys").param("version",RUN)).andExpect(jsonPath("$.total").value(0));
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET DETAIL_LIMIT=3,DUPLICATE_SAMPLES=1");
        add(false,1,"a",true,2,1,null);
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET PUBLISHED_AT='20000101000000'");
        mvc.perform(get(DAILY+"/duplicate-keys").param("version",RUN)).andExpect(jsonPath("$.total").value(0));
        assertThat(repo.expire("20000102000000")).isEqualTo(1);
        mvc.perform(get(DAILY)).andExpect(jsonPath("$.duplicateCount").value(6)).andExpect(jsonPath("$.duplicateSamples").value(0));
    }

    @ParameterizedTest @EnumSource(MetadataDbType.class)
    void archivedRowRulesExcludeOnlyMatchingMembersAndFreezeCountsForExports(MetadataDbType type) throws Exception {
        setup(type);
        header("TSS_BCOMP_FULL_ARCHIVE_NEW",-1,5);header("TSS_BCOMP_RESULT_NEW",-1,5);
        jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=1");
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET FULL_ARCHIVE_VERSION=1");
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_SAMPLE_LIMIT) VALUES(1,'2',-1)");
        jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE) VALUES(1,'id','1'),(1,'v','1')");
        try(var connection=ds.getConnection()){FullSampleTables.ensure(connection,1);}
        add(true,1,"a",true,3,2,"hide");add(true,2,"a",false,3,2,null);add(true,3,"a",true,3,2,"keep");
        add(true,4,"a",false,3,2,null);add(true,5,"a",true,3,2,"keep");
        try(var beans=new AnnotationConfigApplicationContext()){
            beans.registerBean(DataSource.class,()->ds);beans.registerBean(ObjectMapper.class,()->json);beans.registerBean(MetadataSqlDialect.class,()->dialect);
            beans.scan("cn.sunline.tss.compare.filter");beans.refresh();
            var controllers=new ArrayList<>(beans.getBeansWithAnnotation(RestController.class).values());
            controllers.add(new FullArchiveController(new FullArchiveRepository(ds,json,dialect),null,json));
            controllers.add(new DailyResultController(new DailyResultRepository(ds,json,dialect)));
            var mvc=MockMvcBuilders.standaloneSetup(controllers.toArray()).setControllerAdvice(new ApiExceptionHandler()).build();
            var row=Map.of("name","hide","conditionSql","difference_type=5 AND a.v='hide'","action","ROW","fields",List.of(),"enabled",true,"configurationIds",List.of(1));
            String rule=json.readTree(mvc.perform(post("/api/difference-rules").contentType("application/json").content(json.writeValueAsBytes(row)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("ruleId").asText();
            var field=Map.of("name","field","conditionSql","difference_type=5","action","FIELD","fields",List.of("v"),"enabled",true,"configurationIds",List.of(1));
            mvc.perform(post("/api/difference-rules").contentType("application/json").content(json.writeValueAsBytes(field))).andExpect(status().isCreated());
            jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE) VALUES(1,'v_old','1')");
            var outdated=Map.of("name","旧字段","conditionSql","1=1","action","FIELD","fields",List.of("v_old"),"enabled",true,"configurationIds",List.of(1));
            mvc.perform(post("/api/difference-rules").contentType("application/json").content(json.writeValueAsBytes(outdated))).andExpect(status().isCreated());
            var current=json.readTree(mvc.perform(get(ARCHIVE+"/current")).andExpect(jsonPath("$.summary.originalDuplicateCount").value(5))
                .andExpect(jsonPath("$.summary.remainingDuplicateCount").value(4)).andExpect(jsonPath("$.summary.excludedRowCount").value(1))
                .andExpect(jsonPath("$.summary.fieldCounts").isEmpty()).andReturn().getResponse().getContentAsByteArray());
            String filter=current.at("/summary/filterId").asText();
            mvc.perform(get(ARCHIVE+"/duplicate-keys").param("filterId",filter)).andExpect(jsonPath("$.items[0].keyRef").value(2))
                .andExpect(jsonPath("$.items[0].originSamples").value(2)).andExpect(jsonPath("$.items[0].destinationSamples").value(2));
            mvc.perform(get(ARCHIVE+"/duplicate-keys").param("filterId",filter).param("view","excluded"))
                .andExpect(jsonPath("$.items[0].keyRef").value(1)).andExpect(jsonPath("$.items[0].destinationSamples").value(0));
            mvc.perform(get(ARCHIVE+"/duplicate-keys/1").param("filterId",filter)).andExpect(status().isNotFound());
            mvc.perform(get(ARCHIVE+"/duplicate-keys/2").param("filterId",filter).param("destinationPage","1").param("size","1"))
                .andExpect(jsonPath("$.origin.items[0].sampleNo").value(3)).andExpect(jsonPath("$.destination.items[0].sampleNo").value(4));
            var daily=mvc.perform(get("/api/results/export").param("date",DATE)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new XSSFWorkbook(new ByteArrayInputStream(daily))) {
                assertThat(book.getSheet("比对键重复")).isNull();
                var summary=book.getSheet("领域汇总").getRow(1);
                assertThat(summary.getCell(6).getNumericCellValue()).isEqualTo(4);
                assertThat(summary.getCell(7).getNumericCellValue()).isEqualTo(2);
                assertThat(summary.getCell(8).getNumericCellValue()).isEqualTo(2);
            }
            mvc.perform(delete("/api/difference-rules/"+rule).param("version","1")).andExpect(status().isNoContent());
            var withRows=mvc.perform(get("/api/results/export").param("date",DATE).param("includeDuplicateSamples","true"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new XSSFWorkbook(new ByteArrayInputStream(withRows))) {
                assertThat(book.getSheet("比对键重复")).isNotNull();
                assertThat(book.getSheet("失效规则")).isNotNull();
                assertThat(book.getSheet("失效规则").getRow(1).getCell(7).toString()).contains("v_old");
            }
            mvc.perform(get(DAILY+"/duplicate-keys").param("version",RUN).param("filterId",filter)).andExpect(jsonPath("$.items[0].keyRef").value(2));
            var export=mvc.perform(get(ARCHIVE+"/filter-export").param("filterId",filter).param("includeDuplicateSamples","true")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new XSSFWorkbook(new ByteArrayInputStream(export))) {
                assertThat(book.getSheet("比对键重复").getPhysicalNumberOfRows()).isEqualTo(6);
                assertThat(book.getSheet("字段统计").getPhysicalNumberOfRows()).isEqualTo(1);
                assertThat(book.getSheet("规则命中").getRow(0).getLastCellNum()).isGreaterThanOrEqualTo((short)7);
            }
            // The default export uses the frozen filter statistics even when a member payload cannot be read.
            jdbc.update("UPDATE TSS_BCOMP_FD_1 SET DETAIL_JSON='invalid JSON' WHERE DIFF_NO=2");
            var statistics=mvc.perform(get(ARCHIVE+"/filter-export").param("filterId",filter))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new XSSFWorkbook(new ByteArrayInputStream(statistics))) {
                assertThat(book.getSheet("比对键重复")).isNull();
                var counts=new HashMap<String,String>();
                for(var rowValue:book.getSheet("统计"))counts.put(rowValue.getCell(0).toString(),rowValue.getCell(1).toString());
                assertThat(counts).containsEntry("原始比对键重复","5.0").containsEntry("剩余比对键重复","4.0");
            }
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20000101000000'");
            mvc.perform(get(ARCHIVE+"/duplicate-keys").param("filterId",filter)).andExpect(status().isGone());
            var tx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(ds));
            var cleanup=tx.execute(status->FullArchiveCleanup.clean(jdbc,"20000102000000"));
            assertThat(cleanup.deletedRecords()).isEqualTo(5);
            mvc.perform(get(DAILY)).andExpect(jsonPath("$.duplicateCount").value(5)).andExpect(jsonPath("$.duplicateSamples").value(0));
        }
    }
}
