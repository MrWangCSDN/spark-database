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
            MockMvc mvc=MockMvcBuilders.standaloneSetup(controllers.toArray()).setControllerAdvice(new ApiExceptionHandler()).build();
            jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE) VALUES(1,'2')");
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
            var summary=json.readTree(mvc.perform(post("/api/full-archives/flow/filters").contentType("application/json").content(json.writeValueAsBytes(Map.of("requestId","flow-request","ruleIds",List.of(rule))))).andExpect(status().isCreated()).andExpect(jsonPath("$.remainingDifferentCount").value(1)).andExpect(jsonPath("$.excludedRowCount").value(1)).andReturn().getResponse().getContentAsByteArray());
            String filter=summary.path("filterId").asText();
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",filter)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].detail.fields[0].name").value("name"));
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4").param("filterId",filter).param("view","excluded")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
            mvc.perform(get("/api/full-archives/flow/field-patterns").param("filterId",filter)).andExpect(status().isOk()).andExpect(jsonPath("$[0].fields[0]").value("name"));
            mvc.perform(delete("/api/difference-rules/"+rule).param("version","1")).andExpect(status().isNoContent());
            mvc.perform(get("/api/full-archives/flow/filters/latest")).andExpect(status().isOk()).andExpect(jsonPath("$.filterId").value(filter));
            byte[] excel=mvc.perform(get("/api/full-archives/flow/filter-export").param("filterId",filter)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(excel))){assertThat(book.getSheet("规则命中").getRow(1).getCell(0).getStringCellValue()).isEqualTo("tolerance");assertThat(book.getSheet("规则命中").getRow(1).getCell(4).getNumericCellValue()).isEqualTo(2);}
            mvc.perform(get("/api/full-archives/flow/differences").param("type","4")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
            jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20000101000000'");
            mvc.perform(get("/api/full-archives/flow")).andExpect(status().isGone());
            mvc.perform(get("/api/difference-filter-runs/"+filter)).andExpect(status().isGone());
        }
    }
}
