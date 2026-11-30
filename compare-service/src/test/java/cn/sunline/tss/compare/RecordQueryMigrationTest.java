package cn.sunline.tss.compare;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RecordQueryMigrationTest {
    @ParameterizedTest @ValueSource(strings={"new","gdb"})
    void additiveMigrationPreservesExistingRowsAndAcceptsTextSnapshots(String dialect) throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="
            +("new".equals(dialect)?"PostgreSQL":"MySQL")+";DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX BIGINT,ORIG_SQL VARCHAR(100),DEST_SQL VARCHAR(100))");
        jdbc.execute("CREATE TABLE TSS_BCOMP_RESULT_NEW(BCOMP_INDEX BIGINT,RESULT_DATE VARCHAR(8),RUN_ID VARCHAR(36))");
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW VALUES(1,'old_source','old_dest')");
        jdbc.update("INSERT INTO TSS_BCOMP_RESULT_NEW VALUES(1,'20261129','published')");
        String migration=Files.readString(Path.of("../sql/add_bcomp_record_query_context_"+dialect+".sql"))
            .replace("START TRANSACTION;","BEGIN;");
        new ResourceDatabasePopulator(new ByteArrayResource(migration.getBytes(StandardCharsets.UTF_8))).execute(source);

        assertThat(jdbc.queryForMap("SELECT * FROM TSS_BCOMP_TABLE_SQL_NEW"))
            .containsEntry("ORIG_SQL","old_source").containsEntry("DEST_SQL","old_dest").containsEntry("RECORD_QUERY_CONFIG",null);
        assertThat(jdbc.queryForMap("SELECT * FROM TSS_BCOMP_RESULT_NEW"))
            .containsEntry("RUN_ID","published").containsEntry("RESULT_DATE","20261129").containsEntry("QUERY_CONTEXT_JSON",null);
        String data="{\"value\":\""+ "快照".repeat(6_000) +"\"}";
        jdbc.update("UPDATE TSS_BCOMP_RESULT_NEW SET QUERY_CONTEXT_JSON=? WHERE BCOMP_INDEX=1",data);
        jdbc.update("UPDATE TSS_BCOMP_TABLE_SQL_NEW SET RECORD_QUERY_CONFIG=? WHERE BCOMP_INDEX=1",data);
        assertThat(jdbc.queryForObject("SELECT QUERY_CONTEXT_JSON FROM TSS_BCOMP_RESULT_NEW",String.class)).isEqualTo(data);
        assertThat(jdbc.queryForObject("SELECT RECORD_QUERY_CONFIG FROM TSS_BCOMP_TABLE_SQL_NEW",String.class)).isEqualTo(data);
    }
}
