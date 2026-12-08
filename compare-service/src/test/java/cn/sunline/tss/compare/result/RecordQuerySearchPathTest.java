package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.configuration.RecordQueryMapping;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RecordQuerySearchPathTest {
    @Test void unqualifiedBaseAndExplicitMappingUseTheSameVisibleSchemaForHighlights() throws Exception {
        String url="jdbc:h2:mem:search_path;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        try (var connection=DriverManager.getConnection(url); var ddl=connection.createStatement()) {
            ddl.execute("CREATE SCHEMA first_schema");
            ddl.execute("CREATE SCHEMA business");
            ddl.execute("CREATE TABLE business.loan_account(id INT, balance INT, hidden_col INT)");
            ddl.execute("CREATE TABLE business.\"MixedCase\"(id INT)");
            ddl.execute("CREATE VIEW first_schema.loan_view AS SELECT * FROM business.loan_account");
            ddl.execute("SET SCHEMA first_schema");
            ddl.execute("SET SCHEMA_SEARCH_PATH first_schema,business");
            var running=new ReadOnlyRecordQuery.RunningQuery(System.nanoTime()+TimeUnit.SECONDS.toNanos(10));
            var names=new RecordQuerySql.Names(name -> name.toLowerCase(Locale.ROOT),false,connection.getCatalog(),null,
                name -> ReadOnlyRecordQuery.visibleSchema(connection,name,running));

            assertThat(connection.getSchema()).isEqualTo("first_schema");
            assertThat(names.schemaFor("loan_account")).isEqualTo("business");
            assertThat(names.schemaFor("MixedCase")).isEqualTo("business");
            assertThat(names.schemaFor("mixedcase")).isNull();
            assertThat(names.schemaFor("loan_view")).isNull();

            var key=new RecordQuerySnapshot.Field("ID","ID",true,1,1);
            var diff=new RecordQuerySnapshot.Field("VALUE","VALUE",false,2,2);
            for (String schema : List.of("business","first_schema")) {
                String source="(SELECT id,balance AS val FROM loan_account) q";
                var columns=List.of(new RecordQuerySnapshot.Column("id",Types.INTEGER,"int4"),
                    new RecordQuerySnapshot.Column("val",Types.INTEGER,"int4"));
                var side=new RecordQuerySnapshot.Side(source,"SELECT * FROM "+source,"",columns,true,
                    new RecordQueryMapping.Lookup(schema+".loan_account",Map.of("ID","id")));
                var lookup=RecordQuerySql.lookup(RecordQuerySql.validate(side),side,true,List.of(key),List.of(diff),names);
                if ("business".equals(schema)) assertThat(lookup.differentColumns()).containsExactly("balance");
                else assertThat(lookup.differentColumns()).isEmpty();
            }
        }
    }
}
