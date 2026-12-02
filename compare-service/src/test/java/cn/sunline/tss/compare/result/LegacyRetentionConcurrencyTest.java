package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.metadata.MetadataDbType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyRetentionConcurrencyTest {
    enum Change { INVALID_END, DUPLICATE_INVALID, REMOVED_TASKS, RECENT_END, ACTIVE, FULL_WIDTH, FULL_WIDTH_STATE }
    static Stream<Arguments> concurrentChanges() {
        return Arrays.stream(MetadataDbType.values()).flatMap(type->Arrays.stream(Change.values()).map(change->Arguments.of(type,change)));
    }

    @ParameterizedTest @MethodSource("concurrentChanges")
    void taskChangesCommittedAfterAgeInspectionProtectDetailsAtDelete(MetadataDbType type,Change change) {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE="+(type==MetadataDbType.GDB?"MySQL":"PostgreSQL")+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("legacy-schema.sql")).execute(source);
        var external=new JdbcTemplate(source);
        external.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(1,'20990101','legacy','D','3','20261125235959')");
        external.update("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_RESULT) VALUES(1,'20990101','legacy','keep','4')");
        var changed=new AtomicBoolean();
        var observed=new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException {
                Connection real=source.getConnection();
                return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{Connection.class},(proxy,method,args)->{
                    Object result=invoke(real,method,args);
                    if(method.getName().equals("prepareStatement") && args[0] instanceof String sql
                        && sql.startsWith("DELETE FROM TSS_BCOMP_DTL_NEW")) {
                        return Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{PreparedStatement.class},(statement,operation,values)->{
                            if(operation.getName().equals("executeLargeUpdate") && changed.compareAndSet(false,true)) {
                                switch(change) {
                                    case INVALID_END -> external.update("UPDATE TSS_BCOMP_TASK_NEW SET END_DATETIME='20260230000000'");
                                    case DUPLICATE_INVALID -> external.update("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE,END_DATETIME) VALUES(1,'20990101','legacy','OTHER','3','20260230000000')");
                                    case REMOVED_TASKS -> external.update("DELETE FROM TSS_BCOMP_TASK_NEW");
                                    case RECENT_END -> external.update("UPDATE TSS_BCOMP_TASK_NEW SET END_DATETIME='20261126000000'");
                                    case ACTIVE -> external.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2'");
                                    case FULL_WIDTH -> external.update("UPDATE TSS_BCOMP_TASK_NEW SET END_DATETIME='２０２６１１２５２３５９５９'");
                                    case FULL_WIDTH_STATE -> external.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='３'");
                                }
                            }
                            return invoke(result,operation,values);
                        });
                    }
                    return result;
                });
            }
            @Override public Connection getConnection(String user,String password) throws SQLException {return getConnection();}
        };
        Long removed=new TransactionTemplate(new DataSourceTransactionManager(observed))
            .execute(status->LegacyDifferenceRetention.clean(new JdbcTemplate(observed),"20261126000000"));
        assertThat(changed).isTrue();
        assertThat(removed).as("unreliable or changed identity: %s/%s",type,change).isZero();
        assertThat(external.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW",Long.class)).isEqualTo(1);
        assertThat(LegacyDifferenceRetention.expired(external,1,"20990101","legacy","20261126000000")).isFalse();
    }

    private static Object invoke(Object target,Method method,Object[] args) throws Throwable {
        try {return method.invoke(target,args);}catch(InvocationTargetException error){throw error.getCause();}
    }
}
