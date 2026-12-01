package cn.sunline.tss.compare;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ByteArrayResource;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class FullArchiveMigrationTest {
    @Test void bothAdditiveMigrationsKeepStageAndCreateIndependentArchiveAndCascades() throws Exception {
        for(String dialect:new String[]{"new","gdb"}) {
            var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(dialect.equals("new")?"PostgreSQL":"MySQL")+";DB_CLOSE_DELAY=-1","sa","");
            var jdbc=new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE TSS_BCOMP_RESULT_NEW(RUN_ID VARCHAR(36))");
            jdbc.execute("CREATE TABLE TSS_BCOMP_FULL_STAGE_NEW(RUN_ID VARCHAR(36),DETAIL_JSON VARCHAR(100))");
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_STAGE_NEW VALUES('active','{}')");
            String ddl=Files.readString(Path.of("../sql/add_bcomp_full_archive_filters_"+dialect+".sql")).replace("START TRANSACTION;","BEGIN;");
            new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(ds);
            assertThat(jdbc.queryForObject("SELECT DETAIL_JSON FROM TSS_BCOMP_FULL_STAGE_NEW WHERE ORIGIN_ROW_JSON IS NULL AND DESTINATION_ROW_JSON IS NULL",String.class)).isEqualTo("{}");
            for(String table:new String[]{"FULL_ARCHIVE","FULL_RECORD","FILTER_RULE","FILTER_BIND","FILTER_RUN","FILTER_DETAIL","FILTER_HIT","FILTER_PATTERN"})
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_"+table+"_NEW",Long.class)).isZero();
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT) VALUES(1,'20261117','run','20261201','b','D',1,1,0,0,0,1,-1,0,0,1,'20261201120000')");
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_RECORD_NEW VALUES('run',2147483650,'4','key',?,?,'[\"amount\"]','{}',NULL)","[\""+"v".repeat(20000)+"\",null]","[\"b\",null]");
            assertThat(jdbc.queryForObject("SELECT CHAR_LENGTH(ORIGIN_ROW_JSON) FROM TSS_BCOMP_FULL_RECORD_NEW",Long.class)).isGreaterThan(20000);
            jdbc.update("INSERT INTO TSS_BCOMP_FILTER_RULE_NEW VALUES('rule','name','a.amount=b.amount','FIELD','[\"amount\"]','1',1,'20261201120000','20261201120000')");
            jdbc.update("INSERT INTO TSS_BCOMP_FILTER_BIND_NEW VALUES('rule',1)");
            jdbc.update("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_RECORD_NEW",Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FILTER_BIND_NEW",Long.class)).isOne();
        }
    }
}
