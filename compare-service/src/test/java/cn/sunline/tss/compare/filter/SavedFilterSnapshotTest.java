package cn.sunline.tss.compare.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.AbstractDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

class SavedFilterSnapshotTest {
    final RuleApiTest fixture=new RuleApiTest();
    final Clock clock=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
    String rule, filter, request;
    @BeforeEach void setup() throws Exception {
        fixture.setup(MetadataDbType.GAUSSDB);
        rule=fixture.create("all","1=1","ROW",List.of());
        request=RuleApiTest.id();
        filter=fixture.apply(request,List.of(rule),201).required("filterId").asText();
    }

    interface Change { void run() throws Exception; }

    /** Use a separate H2 connection to commit between reads, after any earlier ResultSet has been consumed. */
    SavedFilters beforeQuery(String sqlFragment,Change change) {
        var once=new AtomicBoolean();
        var source=new AbstractDataSource(){
            @Override public Connection getConnection() throws SQLException {
                var delegate=fixture.jdbc.getDataSource().getConnection();
                return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                    if(method.getName().equals("prepareStatement") && args[0].toString().contains(sqlFragment) && once.compareAndSet(false,true)){
                        var writer=Executors.newSingleThreadExecutor();
                        try {
                            writer.submit(()->{change.run();return null;}).get(5,TimeUnit.SECONDS);
                        } catch(java.util.concurrent.ExecutionException e) { throw e.getCause(); }
                        finally {writer.shutdownNow();}
                    }
                    try{return method.invoke(delegate,args);}
                    catch(InvocationTargetException e){throw e.getCause();}
                });
            }
            @Override public Connection getConnection(String user,String password) throws SQLException {return getConnection();}
        };
        FilterStore store=new FilterStore(source,MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),clock);
        return new SavedFilters(store,new DifferenceRules(store));
    }

    void cleanup(){assertThat(fixture.jdbc.update("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",fixture.runId)).isOne();}

    @Test void logsNewScansAndSafeFailuresButSkipsCachedViews() {
        var logger = (Logger) LoggerFactory.getLogger(ArchiveFilterPass.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var filters=SavedFilters.forDataSource(fixture.jdbc.getDataSource(),MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),clock);
            assertThat(filters.current(fixture.runId,false).state()).isEqualTo("READY");
            assertThat(filters.current(fixture.runId,false).state()).isEqualTo("READY");
            fixture.jdbc.update("UPDATE TSS_BCOMP_FD_2 SET FIELDS_JSON='sensitive-test-field-value' WHERE LINE_RESULT='4'");
            assertThat(filters.current(fixture.otherId,false).errorCode()).isEqualTo("ARCHIVE_ROW_INVALID");
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .satisfiesExactly(
                    message->assertThat(message).contains(fixture.runId,"phase=FILTER_SCAN state=START","table=TSS_BCOMP_FD_1"),
                    message->assertThat(message).contains(fixture.runId,"state=DONE","processedRows=4","excludedRows=4","elapsedMs="),
                    message->assertThat(message).contains(fixture.otherId,"state=START","table=TSS_BCOMP_FD_2"),
                    message->assertThat(message).contains(fixture.otherId,"state=FAILED","diagnostic=ARCHIVE_ROW_INVALID")
                        .doesNotContain("sensitive-test-field-value"));
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test void automaticReadRechecksTheRuleSetAfterAConcurrentRuleEditDuringMaterialization() {
        var filters=beforeQuery("INSERT INTO TSS_BCOMP_FILTER_DETAIL_NEW",()->
            fixture.jdbc.update("UPDATE TSS_BCOMP_FILTER_RULE_NEW SET CONDITION_SQL='1=2',VERSION=VERSION+1 WHERE RULE_ID=?",rule));
        var view=filters.current(fixture.runId,false);
        assertThat(view.state()).isEqualTo("READY");
        assertThat(view.summary().rules().get(0).version()).isEqualTo(2);
        assertThat(view.summary().remainingDifferentCount()).isEqualTo(2);
        assertThat(filters.latest(fixture.runId).filterId()).isEqualTo(filter);
    }

    @Test void concurrentReadersMaterializeOneAutomaticVersion() throws Exception {
        var filters=SavedFilters.forDataSource(fixture.jdbc.getDataSource(),MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),clock);
        var gate=new java.util.concurrent.CountDownLatch(1);
        var pool=Executors.newFixedThreadPool(4);
        try {
            var reads=new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for(int i=0;i<4;i++) reads.add(pool.submit(()->{
                gate.await();return filters.current(fixture.runId,false).requireSummary().filterId();
            }));
            gate.countDown();
            var versions=new java.util.HashSet<String>();
            for(var read:reads)versions.add(read.get(5,TimeUnit.SECONDS));
            assertThat(versions).hasSize(1);
            assertThat(fixture.count("RUN")).isEqualTo(2); // one manual and one automatic
        } finally {pool.shutdownNow();}
    }

    @Test void detailKeepsHitsFromSameSnapshotWhenCleanupCommitsAfterSummaryRead(){
        var reader=beforeQuery("FROM TSS_BCOMP_FILTER_HIT_NEW",this::cleanup);
        var old=reader.get(filter);
        assertThat(old.hitRowCount()).isEqualTo(4);
        assertThat(old.ruleHits().get(0).matchedRows()).isEqualTo(4);
        assertThatThrownBy(()->reader.get(filter)).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("FILTER_NOT_FOUND"));
    }

    @Test void latestReadsPointerAndFrozenSummaryBeforeConcurrentCascade(){
        var reader=beforeQuery("FROM TSS_BCOMP_FILTER_RUN_NEW WHERE FILTER_ID=?",this::cleanup);
        assertThat(reader.latest(fixture.runId).filterId()).isEqualTo(filter);
        assertThatThrownBy(()->reader.latest(fixture.runId)).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("ARCHIVE_NOT_FOUND"));
    }

    @Test void listReadsCountAndPageBeforeConcurrentPublication(){
        var reader=beforeQuery("SELECT FILTER_ID FROM TSS_BCOMP_FILTER_RUN_NEW WHERE ARCHIVE_RUN_ID",()->fixture.apply(RuleApiTest.id(),List.of(rule),201));
        var old=reader.list(fixture.runId,0,20);
        assertThat(old.total()).isOne();
        assertThat(old.items()).extracting(FilterSummary::filterId).containsExactly(filter);
        assertThat(reader.list(fixture.runId,0,20).total()).isEqualTo(2);
    }

    @Test void conflictRecoveryRechecksArchiveAfterRollbackBeforeReplaying(){
        String contested=RuleApiTest.id();
        var reader=beforeQuery("FOR UPDATE",()->{
            // A different publisher wins after the initial read misses, before this writer locks the archive.
            fixture.apply(contested,List.of(rule),201);
            fixture.jdbc.update("UPDATE TSS_BCOMP_FULL_ARCHIVE_NEW SET PUBLISHED_AT='20260101000000' WHERE RUN_ID=?",fixture.runId);
            try(var c=fixture.jdbc.getDataSource().getConnection();var ps=c.prepareStatement(
                "UPDATE TSS_BCOMP_FILTER_RUN_NEW SET REQUEST_ID=? WHERE FILTER_ID=?")){
                ps.setString(1,contested);ps.setString(2,filter);ps.executeUpdate();
            }
        });
        assertThatThrownBy(()->reader.apply(fixture.runId,new SavedFilters.Apply(contested,List.of(rule))))
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("ARCHIVE_EXPIRED"));
    }
}
