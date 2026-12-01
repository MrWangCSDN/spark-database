package cn.sunline.tss.compare.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.sql.*;
import java.util.UUID;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;
import org.junit.jupiter.params.provider.CsvSource;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class FullSampleTablesTest {
    private DriverManagerDataSource source(String mode) throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+mode+";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000","sa","");
        try(var c=ds.getConnection();var s=c.createStatement()){s.execute("CREATE TABLE TSS_BCOMP_FULL_ARCHIVE_NEW(RUN_ID VARCHAR(36) PRIMARY KEY)");}
        return ds;
    }
    @Test void routesOnlyPositiveStableIdsAndFrozenVersions() {
        assertThat(FullSampleTables.tableName(34)).isEqualTo("TSS_BCOMP_FD_34");
        assertThat(FullSampleTables.recordTable(34,0)).isEqualTo("TSS_BCOMP_FULL_RECORD_NEW");
        assertThat(FullSampleTables.recordTable(34,1)).isEqualTo("TSS_BCOMP_FD_34");
        for(long n:new long[]{0,-1,Long.MIN_VALUE})assertThatThrownBy(()->FullSampleTables.tableName(n)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->FullSampleTables.recordTable(34,2)).isInstanceOf(IllegalArgumentException.class);
    }
    @ParameterizedTest @ValueSource(strings={"PostgreSQL","MySQL"})
    void autoCreationIsIdempotentAndKeepsRunsConfigsAndLargeValues(String mode) throws Exception {
        var ds=source(mode);
        try(var c=ds.getConnection();var s=c.createStatement()) {
            assertThat(FullSampleTables.ready(c,34)).isFalse();
            FullSampleTables.ensure(c,34);FullSampleTables.ensure(c,367);
            assertThat(FullSampleTables.ready(c,34)).isTrue();
            s.execute("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW VALUES('r1'),('r2'),('r3')");
            String raw="[\""+"值".repeat(20000)+"\",null]";
            try(var p=c.prepareStatement("INSERT INTO TSS_BCOMP_FD_34(RUN_ID,DIFF_NO,LINE_RESULT,ORIGIN_ROW_JSON,FIELDS_JSON,DETAIL_JSON) VALUES(?,2147483650,'4',?,'[]','{}')")) {
                for(String run:new String[]{"r1","r2"}){p.setString(1,run);p.setString(2,raw);p.executeUpdate();}
            }
            s.execute("INSERT INTO TSS_BCOMP_FD_367(RUN_ID,DIFF_NO,LINE_RESULT,FIELDS_JSON,DETAIL_JSON) VALUES('r3',1,'3','[]','{}')");
            FullSampleTables.ensure(c,34);
            try(var r=s.executeQuery("SELECT ORIGIN_ROW_JSON FROM TSS_BCOMP_FD_34 WHERE RUN_ID='r1'")){assertThat(r.next()).isTrue();assertThat(r.getString(1)).isEqualTo(raw);}
            s.execute("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='r1'");
            try(var r=s.executeQuery("SELECT RUN_ID FROM TSS_BCOMP_FD_34")){assertThat(r.next()).isTrue();assertThat(r.getString(1)).isEqualTo("r2");assertThat(r.next()).isFalse();}
            try(var r=s.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_FD_367")){r.next();assertThat(r.getInt(1)).isEqualTo(1);}
        }
    }
    @ParameterizedTest @ValueSource(strings={"PostgreSQL","MySQL"})
    void concurrentCreationConvergesWithoutRecreatingOrClearingData(String mode) throws Exception {
        var ds=source(mode);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var jobs=new java.util.ArrayList<Future<Boolean>>();
            for(int i=0;i<2;i++)jobs.add(pool.submit(()->{start.await();try(var c=ds.getConnection()){FullSampleTables.ensure(c,34);return FullSampleTables.ready(c,34);}}));
            start.countDown();for(var job:jobs)assertThat(job.get(15,TimeUnit.SECONDS)).isTrue();
        }finally{pool.shutdownNow();}
    }
    @ParameterizedTest @ValueSource(strings={"jdbc:gdb:test","jdbc:gbase:test","driver"})
    void vendorUrlAndDriverFallbacksUseLongtext(String marker) throws Exception {
        var ds=source("MySQL");var ddl=new java.util.ArrayList<String>();
        try(var raw=ds.getConnection()) {
            var original=raw.getMetaData();
            var metadata=(DatabaseMetaData)java.lang.reflect.Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(),new Class<?>[]{DatabaseMetaData.class},(p,m,a)->{
                if(m.getName().equals("getDatabaseProductName"))return original.getDatabaseProductName();
                if(m.getName().equals("getURL"))return marker.equals("driver")?"jdbc:vendor:test":marker;
                if(m.getName().equals("getDriverName"))return marker.equals("driver")?"GBase JDBC Driver":"Vendor Driver";
                try{return m.invoke(original,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
            });
            var connection=(Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(p,m,a)->{
                if(m.getName().equals("getMetaData"))return metadata;
                Object value;try{value=m.invoke(raw,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                if(m.getName().equals("createStatement"))return java.lang.reflect.Proxy.newProxyInstance(Statement.class.getClassLoader(),new Class<?>[]{Statement.class},(q,n,b)->{
                    if(n.getName().equals("execute")&&b!=null&&b[0] instanceof String sql)ddl.add(sql);
                    try{return n.invoke(value,b);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                });
                return value;
            });
            FullSampleTables.ensure(connection,34);
            assertThat(ddl.get(0)).contains("ORIGIN_ROW_JSON LONGTEXT");
        }
    }
    @ParameterizedTest
    @CsvSource({"MySQL,LONGTEXT,536870911,true","PostgreSQL,text,0,true","openGauss,text,0,true",
        "MySQL,TEXT,65535,false","PostgreSQL,varchar,4096,false"})
    void recognizesNativeTextTypesWithDriverReportedPrecision(String product,String nativeType,int precision,boolean valid) throws Exception {
        try(var raw=source("PostgreSQL").getConnection()) {
            FullSampleTables.ensure(raw,34);
            String sql="SELECT * FROM TSS_BCOMP_FD_34 WHERE 1=0";
            try(var statement=raw.prepareStatement(sql);var result=statement.executeQuery()) {
                var columns=mock(ResultSetMetaData.class,delegatesTo(result.getMetaData()));
                int jdbcType=product.equals("MySQL")?Types.LONGVARCHAR:Types.VARCHAR;
                if(product.equals("MySQL") && valid) {
                    var session=mock(com.mysql.cj.Session.class,RETURNS_DEEP_STUBS);
                    when(session.getServerSession().getCharsetSettings().getMaxBytesPerChar(anyInt(),anyString())).thenReturn(4);
                    var name=new com.mysql.cj.util.LazyString("x");
                    var field=new com.mysql.cj.result.Field(name,name,name,name,name,4_294_967_295L,252,(short)0,0,
                        45,"UTF-8",com.mysql.cj.MysqlType.LONGTEXT);
                    var driverColumns=new com.mysql.cj.jdbc.result.ResultSetMetaData(session,new com.mysql.cj.result.Field[]{field},false,false,null);
                    assertThat(driverColumns.getPrecision(1)).isEqualTo(precision);
                    nativeType=driverColumns.getColumnTypeName(1);
                    precision=driverColumns.getPrecision(1);
                    jdbcType=driverColumns.getColumnType(1);
                }
                for(int i=5;i<=8;i++) {
                    doReturn(nativeType).when(columns).getColumnTypeName(i);
                    doReturn(precision).when(columns).getPrecision(i);
                    doReturn(jdbcType).when(columns).getColumnType(i);
                }
                var rows=mock(ResultSet.class);
                when(rows.getMetaData()).thenReturn(columns);
                var query=mock(PreparedStatement.class);
                when(query.executeQuery()).thenReturn(rows);
                var metadata=mock(DatabaseMetaData.class,delegatesTo(raw.getMetaData()));
                doReturn(product).when(metadata).getDatabaseProductName();
                var connection=mock(Connection.class,delegatesTo(raw));
                doReturn(query).when(connection).prepareStatement(sql);
                doReturn(metadata).when(connection).getMetaData();
                if(valid)assertThat(FullSampleTables.ready(connection,34)).isTrue();
                else assertThatThrownBy(()->FullSampleTables.ready(connection,34)).isInstanceOf(SQLException.class);
            }
        }
    }

    @Test void rejectsCompositeCascadeThatCanLeaveASingleSidedDifferenceOrphaned() throws Exception {
        try(var c=source("PostgreSQL").getConnection();var s=c.createStatement()) {
            s.execute("ALTER TABLE TSS_BCOMP_FULL_ARCHIVE_NEW ADD P VARCHAR(64)");
            s.execute("ALTER TABLE TSS_BCOMP_FULL_ARCHIVE_NEW ADD UNIQUE(RUN_ID,P)");
            s.execute("""
                CREATE TABLE TSS_BCOMP_FD_34(RUN_ID VARCHAR(36) NOT NULL,DIFF_NO BIGINT NOT NULL,LINE_RESULT VARCHAR(1) NOT NULL,
                    COMP_INDEX_STR VARCHAR(1000),ORIGIN_ROW_JSON TEXT,DESTINATION_ROW_JSON TEXT,FIELDS_JSON TEXT NOT NULL,
                    DETAIL_JSON TEXT NOT NULL,PATTERN_ID VARCHAR(64),PRIMARY KEY(RUN_ID,DIFF_NO),
                    FOREIGN KEY(RUN_ID,PATTERN_ID) REFERENCES TSS_BCOMP_FULL_ARCHIVE_NEW(RUN_ID,P) ON DELETE CASCADE)
                """);
            s.execute("CREATE INDEX TSS_FD_34_K ON TSS_BCOMP_FD_34(RUN_ID,LINE_RESULT,PATTERN_ID,DIFF_NO)");
            s.execute("INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW VALUES('r1','p')");
            s.execute("INSERT INTO TSS_BCOMP_FD_34(RUN_ID,DIFF_NO,LINE_RESULT,FIELDS_JSON,DETAIL_JSON) VALUES('r1',1,'2','[]','{}')");
            s.execute("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW");
            try(var rows=s.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_FD_34")) {
                rows.next();assertThat(rows.getLong(1)).isOne();
            }
            assertThatThrownBy(()->FullSampleTables.ensure(c,34)).isInstanceOf(SQLException.class);
            assertThatThrownBy(()->FullSampleTables.ready(c,34)).isInstanceOf(SQLException.class);
        }
    }
    @Test void rejectsNarrowOrNullableManagedColumns() throws Exception {
        var ds=source("PostgreSQL");
        try(var c=ds.getConnection();var s=c.createStatement()) {
            s.execute("CREATE TABLE TSS_BCOMP_FD_34(RUN_ID VARCHAR(3) NOT NULL,DIFF_NO BIGINT NOT NULL,LINE_RESULT VARCHAR(1),COMP_INDEX_STR VARCHAR(1000),ORIGIN_ROW_JSON TEXT,DESTINATION_ROW_JSON TEXT,FIELDS_JSON TEXT NOT NULL,DETAIL_JSON TEXT NOT NULL,PATTERN_ID VARCHAR(64),PRIMARY KEY(RUN_ID,DIFF_NO),FOREIGN KEY(RUN_ID) REFERENCES TSS_BCOMP_FULL_ARCHIVE_NEW(RUN_ID) ON DELETE CASCADE)");
            assertThatThrownBy(()->FullSampleTables.ensure(c,34)).isInstanceOf(SQLException.class);
        }
    }
    @Test void repairsMissingIndexBeforeReportingReady() throws Exception {
        var ds=source("PostgreSQL");
        try(var c=ds.getConnection();var s=c.createStatement()) {
            FullSampleTables.ensure(c,34);s.execute("DROP INDEX TSS_FD_34_K");
            assertThat(FullSampleTables.ready(c,34)).isFalse();
            FullSampleTables.ensure(c,34);assertThat(FullSampleTables.ready(c,34)).isTrue();
        }
    }
    @Test void rejectsWrongExistingStructureAndNeverRunsDdlInCallerTransaction() throws Exception {
        var ds=source("PostgreSQL");
        try(var c=ds.getConnection();var s=c.createStatement()) {
            s.execute("CREATE TABLE TSS_BCOMP_FD_34(KEEP_VALUE VARCHAR(20))");s.execute("INSERT INTO TSS_BCOMP_FD_34 VALUES('preserve')");
            assertThatThrownBy(()->FullSampleTables.ensure(c,34)).isInstanceOf(SQLException.class);
            try(var r=s.executeQuery("SELECT KEEP_VALUE FROM TSS_BCOMP_FD_34")){r.next();assertThat(r.getString(1)).isEqualTo("preserve");}
            c.setAutoCommit(false);
            assertThatThrownBy(()->FullSampleTables.ensure(c,367)).isInstanceOf(SQLException.class);c.rollback();c.setAutoCommit(true);
            assertThat(FullSampleTables.ready(c,367)).isFalse();
        }
    }
}
