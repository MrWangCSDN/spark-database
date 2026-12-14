package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Optional PostgreSQL 11+ test. Use a disposable database, with currentSchema in the JDBC URL. */
@EnabledIfEnvironmentVariable(named = "BD_SQL_TEST_PG_URL", matches = ".+")
class PostgresConfigurationSqlTest {
    @Test void excludesNonKeyColumnsOfCoveringIndexesAndInvalidKeyTypes() throws Exception {
        var db = new Database(System.getenv("BD_SQL_TEST_PG_URL"), System.getenv("BD_SQL_TEST_PG_USER"),
            System.getenv("BD_SQL_TEST_PG_PASSWORD"),"org.postgresql.Driver","0",null);
        String name = "qa_keys_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            stmt.execute("create table "+name+"(id int, obsolete int, tenant int, memo text, status int)");
            try {
                stmt.execute("alter table "+name+" drop column obsolete");
                stmt.execute("create unique index "+name+"_covered on "+name+"(tenant,id) include(memo)");
                stmt.execute("create unique index "+name+"_partial on "+name+"(status) where tenant>0");
                stmt.execute("create unique index "+name+"_computed on "+name+"(lower(memo),status)");
                stmt.execute("create index "+name+"_ordinary on "+name+"(id)");
                var query=ConfigurationQuery.parse("select id,tenant,status from "+name,true);
                var side=ConfigurationSqlInspector.inspect(db,query,true);
                assertThat(side.keys()).hasSize(1);
                assertThat(side.keys().get(0).columns()).containsExactly("tenant","id");
                assertThat(side.keys().get(0).type()).isEqualTo("UNIQUE_INDEX");
                assertThat(side.keys().get(0).name()).isEqualTo(name+"_covered");
            } finally {
                stmt.execute("drop table "+name);
            }
        }
    }
}
