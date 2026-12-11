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
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TssConfigurationExportTest {
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private MockMvc mvc;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        var exporter = new TssConfigurationExporter(source, 30, 357);
        mvc = MockMvcBuilders.standaloneSetup(new TssConfigurationExportController(exporter))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void downloadsSavedTypeTwoConfigurationsInOrderWithBothSidesAndTableSuffixes() throws Exception {
        jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_TYPE,BCOMP_NAME,SOURCE_TABLE_NAME,CONFIGURATION_NAME,BCOMP_SAMPLE_LIMIT) "
            + "VALUES(200,'2','acct_1','acct','中文配置',-1),(77,'2','acct',NULL,NULL,NULL),"
            + "(155,'2','bill_2',NULL,NULL,NULL),(9,'1','other-type',NULL,NULL,NULL)");
        String orig = "(SELECT ID, '甲''乙' AS NOTE\nFROM acct WHERE tag = 'a\\b') orig";
        String dest = "(SELECT ID, NOTE FROM ccbs_base.acct) dest";
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_SQL,DEST_SQL) VALUES(77,?,?),(155,?,?),(200,?,?)",
            orig, dest, orig, dest, orig, dest);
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
