package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Optional PostgreSQL 11+ test. Use a disposable database, with currentSchema in the JDBC URL. */
@EnabledIfEnvironmentVariable(named = "BD_SQL_TEST_PG_URL", matches = ".+")
class PostgresConfigurationSqlTest {
    private Database database() {
        return new Database(System.getenv("BD_SQL_TEST_PG_URL"), System.getenv("BD_SQL_TEST_PG_USER"),
            System.getenv("BD_SQL_TEST_PG_PASSWORD"),"org.postgresql.Driver","0",null);
    }

    @Test void looksUpTheSameVisibleTableAsExplainBeyondTheFirstSchema() throws Exception {
        Database db = database();
        var path = new Database(db.url().replaceFirst("(?i)([?&]currentSchema=)", "$1pg_catalog,"),
            db.user(),db.password(),db.driver(),db.encryption(),db.key());
        String name = "qa_visible_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            stmt.execute("create table "+name+"(id int primary key)");
            try {
                for (String table : java.util.List.of(name, "\""+connection.getSchema()+"\"."+name)) {
                    var query=ConfigurationQuery.parse("select id from "+table,true);
                    var side=ConfigurationSqlInspector.inspect(path,query,true);
                    assertThat(side.keys()).hasSize(1);
                    assertThat(side.keys().get(0).columns()).containsExactly("id");
                }
            } finally {
                stmt.execute("drop table "+name);
            }
        }
    }

    @Test void distinguishesQuotedAliasesAndUnqualifiedRightOrFullJoinKeys() throws Exception {
        Database db=database();
        String name="qa_join_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            stmt.execute("create table "+name+"(id int primary key)");
            try {
                var good=ConfigurationQuery.parse("select \"a\".id from "+name+" A join "+name+" b on a.id=b.id",true);
                assertThat(ConfigurationSqlInspector.inspect(db,good,true).keys()).hasSize(1);
                for (String sql : java.util.List.of(
                        "select \"A\".id from "+name+" a join "+name+" \"A\" on true",
                        "select id from "+name+" a right join "+name+" d using(id)",
                        "select id from "+name+" a full join "+name+" d using(id)",
                        "select id from "+name+" a natural right join "+name+" d")) {
                    assertThatThrownBy(() -> ConfigurationSqlInspector.inspect(db,ConfigurationQuery.parse(sql,true),true))
                        .as(sql).isInstanceOf(cn.sunline.tss.compare.api.ApiException.class).hasMessageContaining("主表");
                }
            } finally {
                stmt.execute("drop table "+name);
            }
        }
    }

    @Test void excludesNonKeyColumnsOfCoveringIndexesAndInvalidKeyTypes() throws Exception {
        Database db=database();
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
