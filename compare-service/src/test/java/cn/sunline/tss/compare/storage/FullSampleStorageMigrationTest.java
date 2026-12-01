package cn.sunline.tss.compare.storage;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ByteArrayResource;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class FullSampleStorageMigrationTest {
    @Test void bothIncrementalUpgradesKeepOldArchivesOnTheirOriginalStorageRoute() throws Exception {
        for(String dialect:new String[]{"new","gdb"}) {
            var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(dialect.equals("new")?"PostgreSQL":"MySQL")+";DB_CLOSE_DELAY=-1","sa","");
            var jdbc=new JdbcTemplate(ds);jdbc.execute("CREATE TABLE TSS_BCOMP_FULL_ARCHIVE_NEW(RUN_ID VARCHAR(36) PRIMARY KEY)");
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW VALUES('old')");
            var ddl=Files.readString(Path.of("../sql/add_bcomp_full_record_storage_"+dialect+".sql"));
            new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(ds);
            assertThat(jdbc.queryForObject("SELECT RECORD_STORAGE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='old'",Integer.class)).isZero();
            jdbc.update("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW VALUES('new',1)");
            assertThatThrownBy(()->jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET RECORD_STORAGE_VERSION=2")).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            try(var c=ds.getConnection()){FullSampleTables.ensure(c,34);}
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW",Long.class)).isEqualTo(2);
        }
    }
    @Test void currentFreshSchemasSupportDynamicTablesAndEmptyRuntimeCleanupWithTheirForeignKeys() throws Exception {
        for(String dialect:new String[]{"new","gdb"}) {
            var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(dialect.equals("new")?"PostgreSQL":"MySQL")+";DB_CLOSE_DELAY=-1","sa","");
            String ddl=Files.readString(Path.of("../sql/create_bcomp_"+dialect+".sql")).replace("START TRANSACTION;","BEGIN;");
            new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(ds);
            try(var c=ds.getConnection()){FullSampleTables.ensure(c,34);}
            var jdbc=new JdbcTemplate(ds);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FD_34",Long.class)).isZero();
            // PostgreSQL's native TRUNCATE rejects a head referenced by any dynamic child, even when empty.
            String cleanup=Files.readString(Path.of("../sql/clear_bcomp_runtime_data_"+dialect+".sql"));
            assertThat(cleanup).contains("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW;");
            if(dialect.equals("new")) assertThat(cleanup.substring(cleanup.indexOf("TRUNCATE TABLE"),cleanup.indexOf("COMMIT;"))).doesNotContain("TSS_BCOMP_FULL_ARCHIVE_NEW");
        }
    }
}
