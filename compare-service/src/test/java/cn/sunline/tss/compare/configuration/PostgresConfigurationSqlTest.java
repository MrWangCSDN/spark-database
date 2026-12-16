package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.sql.DriverManager;
import java.util.List;
import java.util.Locale;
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

    @Test void checksTheResolvedMainTableWhenPostgresQuotesChangeItsCase() throws Exception {
        Database db=database();
        var repository=org.mockito.Mockito.mock(ConfigurationRepository.class);
        org.mockito.Mockito.when(repository.database(1L)).thenReturn(db);
        var analyzer=new ConfigurationSqlAnalyzer(repository);
        String name="qa_primary_"+UUID.randomUUID().toString().replace("-","");
        String upper=name.toUpperCase(Locale.ROOT);
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                stmt.execute("create table "+name+"(id int primary key)");
                stmt.execute("create table \""+upper+"\"(id int primary key)");
                connection.commit();
                var equivalent=new TableSqlConfiguration(1,1,upper,"select id from \""+name+"\"");
                assertThat(analyzer.inspect(new ConfigurationCommand(null,equivalent,List.of()))
                    .analysis().fields()).hasSize(1);
                var distinct=new TableSqlConfiguration(1,1,upper,"select id from \""+upper+"\"");
                assertThatThrownBy(() -> analyzer.inspect(new ConfigurationCommand(null,distinct,List.of())))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("主表不一致").hasMessageContaining(name).hasMessageContaining(upper);
            } finally {
                connection.rollback();
                stmt.execute("drop table if exists "+name+",\""+upper+"\"");
                connection.commit();
            }
        }
    }

    @Test void supportsTwoNotExistsDateLookupsInDirectAndAxonWrappedQueries() throws Exception {
        Database db=database();
        var repository=org.mockito.Mockito.mock(ConfigurationRepository.class);
        org.mockito.Mockito.when(repository.database(1L)).thenReturn(db);
        var analyzer=new ConfigurationSqlAnalyzer(repository);
        String suffix=UUID.randomUUID().toString().replace("-","");
        String loans="qa_loans_"+suffix;
        String calendar="qa_calendar_"+suffix;
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            try {
                stmt.execute("create table "+loans+"(bill int,tenant int,due_date date,status int,primary key(tenant,bill))");
                stmt.execute("create table "+calendar+"(txn_dt date)");
                stmt.execute("insert into "+calendar+" values (date '2026-12-15')");
                stmt.execute("insert into "+loans+" select n,1,date '2026-12-15'-n,1 from generate_series(89,92) n");
                String query="""
                    select bill,tenant,status from %1$s a
                    where not exists (select 1 from %1$s d where d.bill=a.bill
                        and d.due_date=(select txn_dt- interval '90 days' from %2$s c))
                      and not exists (select 1 from %1$s d where d.bill=a.bill
                        and d.due_date=(select c.txn_dt - interval '91 days' from %2$s c where c.txn_dt is not null))
                    """.formatted(loans,calendar);
                String wrapper="(select result_q.\"bill\",result_q.\"tenant\",result_q.\"status\" from (\n"
                        +query+"\n) result_q) dest";
                var sql=new TableSqlConfiguration(1,1,query,wrapper);
                var checked=analyzer.inspect(new ConfigurationCommand(null,sql,List.of()));
                assertThat(checked.analysis().keyOptions()).singleElement().satisfies(key ->
                        assertThat(key.columns()).containsExactly("tenant","bill"));
                assertThat(checked.analysis().fields()).extracting(FieldRule::name).containsExactly("bill","tenant","status");
                assertThat(checked.analysis().fields()).extracting(FieldRule::indexFlag).containsExactly("1","1","0");
                verifyExportAfterFailedExplain(db,loans,checked);
                for (String side:List.of(checked.sql().origSql(),checked.sql().destSql())) {
                    try (var rows=stmt.executeQuery("select bill from "+side+" order by bill")) {
                        var bills=new java.util.ArrayList<Integer>();
                        while (rows.next()) bills.add(rows.getInt(1));
                        assertThat(bills).containsExactly(89,92);
                    }
                }
            } finally {
                stmt.execute("drop table if exists "+loans+","+calendar);
            }
        }
    }

    private static void verifyExportAfterFailedExplain(Database db, String table, ConfigurationSqlAnalyzer.Checked checked) {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        var jdbc=new JdbcTemplate(source);
        jdbc.update("""
            insert into TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_URL,DATABASE_USER,
                DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION) values(1,?,?,?,?,'0')
            """,db.url(),db.user(),db.password(),db.driver());
        var repository=new ConfigurationRepository(source,30);
        for (int i=1; i<=3; i++) {
            var basic=new BasicConfiguration(i,table+"_"+i,"loan",null,null,null,"1",1,null,64,table,"日期排除",null);
            repository.insert(new ConfigurationCommand(basic,checked.sql(),checked.analysis().fields()),null);
        }
        var exporter=new TssConfigurationExporter(source,30,100);
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set DEST_SQL=? where BCOMP_INDEX=1",
            checked.sql().destSql().replace("d.due_date","d.missing_date"));
        // PostgreSQL aborts the current transaction after EXPLAIN fails. The next check must still work.
        assertThatThrownBy(exporter::export).isInstanceOfSatisfying(TssExportValidation.Failed.class, failure -> {
            assertThat(failure.total).isEqualTo(3);
            assertThat(failure.issues).singleElement().satisfies(row -> {
                assertThat(row.bcompIndex()).isOne();
                assertThat(row.code()).isEqualTo("SQL_FIELD_NOT_FOUND");
                assertThat(row.message()).contains("目标 SQL EXPLAIN").doesNotContain(db.url());
            });
        });
        // PostgreSQL can echo the literal in a conversion error. The downloadable report must not.
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set DEST_SQL=? where BCOMP_INDEX=1",
            "select bill,tenant,status from "+table+" where bill='private_customer_value'");
        assertThatThrownBy(exporter::export).isInstanceOfSatisfying(TssExportValidation.Failed.class, failure ->
            assertThat(failure.issues).singleElement().satisfies(row -> {
                assertThat(row.code()).isEqualTo("SQL_EXPLAIN_FAILED");
                assertThat(row.message()).contains("目标 SQL EXPLAIN").doesNotContain("private_customer_value",db.url());
            }));
        jdbc.update("update TSS_BCOMP_TABLE_SQL_NEW set DEST_SQL=? where BCOMP_INDEX=1",checked.sql().destSql());
        assertThat(new String(exporter.export(),java.nio.charset.StandardCharsets.UTF_8).lines()).hasSize(4);
    }

    @Test void matchesComputedAndOrdinaryAliasesByTheirFinalNames() throws Exception {
        Database db=database();
        var repository=org.mockito.Mockito.mock(ConfigurationRepository.class);
        org.mockito.Mockito.when(repository.database(1L)).thenReturn(db);
        var analyzer=new ConfigurationSqlAnalyzer(repository);
        String name="qa_alias_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            stmt.execute("create table "+name+"(a int primary key,old_amt numeric,new_amt numeric)");
            try {
                String source="select max(a) as a,sum(old_amt) as balance from "+name;
                String target="select new_amt as \"Balance\",a from "+name;
                var sql=new TableSqlConfiguration(1,1,source,target);
                var analysis=analyzer.inspect(new ConfigurationCommand(null,sql,List.of())).analysis();
                assertThat(analysis.keyOptions()).singleElement().satisfies(key ->
                    assertThat(key.columns()).containsExactly("a"));
                assertThat(analysis.fields()).extracting(FieldRule::name).containsExactly("a","balance");
                assertThat(analysis.fields()).extracting(FieldRule::indexFlag).containsExactly("1","0");
                assertThat(analysis.fields()).extracting(FieldRule::newIndex).containsExactly(2L,1L);
                String renamed="select a as a1,old_amt as balance from "+name;
                var invalid=new TableSqlConfiguration(1,1,renamed,renamed);
                assertThatThrownBy(() -> analyzer.inspect(new ConfigurationCommand(null,invalid,List.of())))
                    .isInstanceOf(ApiException.class).hasMessageContaining("结果列名").hasMessageContaining("主键缺少 a");
            } finally {
                stmt.execute("drop table "+name);
            }
        }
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
                for (String table : List.of(name, "\""+connection.getSchema()+"\"."+name)) {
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
                for (String sql : List.of(
                        "select \"A\".id from "+name+" a join "+name+" \"A\" on true",
                        "select id from "+name+" a right join "+name+" d using(id)",
                        "select id from "+name+" a full join "+name+" d using(id)",
                        "select id from "+name+" a natural right join "+name+" d")) {
                    assertThatThrownBy(() -> ConfigurationSqlInspector.inspect(db,ConfigurationQuery.parse(sql,true),true))
                        .as(sql).isInstanceOf(ApiException.class).hasMessageContaining("主表");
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

    @Test void groupedMembershipExcludesExactlyOneMatchingTransactionOnBothSides() throws Exception {
        Database db=database();
        var repository=org.mockito.Mockito.mock(ConfigurationRepository.class);
        org.mockito.Mockito.when(repository.database(1L)).thenReturn(db);
        var analyzer=new ConfigurationSqlAnalyzer(repository);
        String suffix=UUID.randomUUID().toString().replace("-","");
        String loans="qa_bill_"+suffix, txn="qa_txn_"+suffix, cal="qa_cal_"+suffix;
        try (var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
             var stmt=connection.createStatement()) {
            try {
                stmt.execute("create table "+loans+"(id int primary key, status int)");
                stmt.execute("create table "+txn+"(id int, day_id int)");
                stmt.execute("create table "+cal+"(day_id int)");
                stmt.execute("insert into "+loans+" values (1,0),(2,0),(3,0),(4,0)");
                stmt.execute("insert into "+txn+" values (2,7),(3,7),(3,7),(4,8),(null,7)");
                stmt.execute("insert into "+cal+" values (7)");
                String query="""
                    select a.id,a.status from %1$s a where not exists (
                      select 1 from %1$s c where c.id=a.id and c.id in (
                        select b.id from %2$s b, %3$s d where b.day_id=d.day_id
                        group by b.id having count(*)=1))
                    """.formatted(loans,txn,cal);
                String target="(select result_q.id,result_q.status from ("+query.replace("count(*)","count(1)")+") result_q) dest";
                var checked=analyzer.inspect(new ConfigurationCommand(null,new TableSqlConfiguration(1,1,query,target),List.of()));
                assertThat(checked.analysis().fields()).extracting(FieldRule::name).containsExactly("id","status");
                assertThat(checked.analysis().keyOptions().get(0).columns()).containsExactly("id");
                String unqualified=query.replace("select b.id from","select id from").replace("group by b.id","group by id");
                var unqualifiedSql=new TableSqlConfiguration(1,1,unqualified,unqualified);
                assertThat(analyzer.inspect(new ConfigurationCommand(null,unqualifiedSql,List.of())).analysis().fields())
                    .extracting(FieldRule::name).containsExactly("id","status");
                // With no id on the calendar PostgreSQL silently counts the outer id once per calendar row.
                String borrowed="select a.id,a.status from "+loans+" a where exists (select 1 from "+loans
                    +" c where c.id=a.id and c.id in (select id from "+cal+" group by id having count(*)=1))";
                try (var rows=stmt.executeQuery("select count(*) from ("+borrowed+") q")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(4);
                }
                for (boolean source : List.of(true,false)) {
                    var mismatch=new TableSqlConfiguration(1,1,source ? borrowed : query,source ? query : borrowed);
                    assertThatThrownBy(() -> analyzer.inspect(new ConfigurationCommand(null,mismatch,List.of())))
                        .isInstanceOf(ApiException.class).hasMessageContaining(source ? "源 SQL" : "目标 SQL","IN 子查询","id");
                }
                for (String side : List.of(checked.sql().origSql(),checked.sql().destSql())) {
                    try (var rows=stmt.executeQuery("select id from "+side+" order by id")) {
                        var ids=new java.util.ArrayList<Integer>();
                        while (rows.next()) ids.add(rows.getInt(1));
                        assertThat(ids).containsExactly(1,3,4);
                    }
                }
            } finally {
                stmt.execute("drop table if exists "+loans+","+txn+","+cal);
            }
        }
    }
}
