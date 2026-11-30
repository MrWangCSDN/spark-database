package cn.sunline.tss.compare;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class TaskDatabaseMigrationTest {
    @Test void fullSchemasKeepDefaultConnectionsAndStoreDifferentTaskConnections() throws Exception {
        for(String dialect:new String[]{"new","gdb"}) {
            var source=source(dialect);
            execute(source,"create_bcomp_"+dialect+".sql");
            var jdbc=new JdbcTemplate(source);
            jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL) VALUES(7,1,2,'source_table','destination_table')");
            assertThatCode(()->jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME) VALUES(7,'20261130','chosen',3,'SIT',4,'UAT')"))
                .doesNotThrowAnyException();
            assertThat(jdbc.queryForMap("SELECT ORIGIN_DATABASE_ID,DESTINATION_DATABASE_ID FROM TSS_BCOMP_TASK_NEW"))
                .containsEntry("ORIGIN_DATABASE_ID",3L).containsEntry("DESTINATION_DATABASE_ID",4L);
            assertThat(jdbc.queryForMap("SELECT ORIG_DATABASE_ID,DEST_DATABASE_ID FROM TSS_BCOMP_TABLE_SQL_NEW"))
                .containsEntry("ORIG_DATABASE_ID",1L).containsEntry("DEST_DATABASE_ID",2L);
            jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH) VALUES(7,'20261129','legacy')");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH='legacy' AND ORIGIN_DATABASE_ID IS NULL AND DESTINATION_DATABASE_ID IS NULL",Integer.class)).isEqualTo(1);
        }
    }

    @Test void incrementalMigrationsPreserveExistingTasksWithoutInventingHistoricalConnections() throws Exception {
        for(String dialect:new String[]{"new","gdb"}) {
            var source=source(dialect);
            var jdbc=new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE TSS_BCOMP_TASK_NEW(BCOMP_INDEX BIGINT,TASK_BUSI_DATE VARCHAR(8),TASK_BATCH VARCHAR(20),TASK_STATE VARCHAR(1),FILE1_ACOUNT BIGINT)");
            jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW VALUES(7,'20261128','old','3',11327317)");
            assertThatCode(()->execute(source,"add_bcomp_task_database_context_"+dialect+".sql"))
                .doesNotThrowAnyException();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=7 AND TASK_STATE='3' AND FILE1_ACOUNT=11327317 AND ORIGIN_DATABASE_ID IS NULL AND ORIGIN_DATABASE_NAME IS NULL AND DESTINATION_DATABASE_ID IS NULL AND DESTINATION_DATABASE_NAME IS NULL",Integer.class))
                .isEqualTo(1);
            jdbc.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BATCH,ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME) VALUES(8,'new',3,?,3,?)","n".repeat(200),"m".repeat(200));
            assertThat(jdbc.queryForObject("SELECT ORIGIN_DATABASE_NAME FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=8",String.class)).hasSize(200);
            assertThat(jdbc.queryForObject("SELECT DESTINATION_DATABASE_ID FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=8",Long.class)).isEqualTo(3);
        }
    }

    private DriverManagerDataSource source(String dialect) {
        return new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(dialect.equals("new")?"PostgreSQL":"MySQL")+";DB_CLOSE_DELAY=-1","sa","");
    }

    private void execute(javax.sql.DataSource source,String script) throws Exception {
        String sql=Files.readString(Path.of("../sql/"+script)).replace("START TRANSACTION;","BEGIN;");
        new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8))).execute(source);
    }
}
