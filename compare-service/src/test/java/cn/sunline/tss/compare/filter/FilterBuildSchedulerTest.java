package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.metadata.MetadataDbType;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

class FilterBuildSchedulerTest {
    @Test void queuedRequestsForOneArchiveLeaveTheOtherWorkerAvailable() throws Exception {
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var builds=new FilterBuildScheduler(2)) {
            var first=builds.submit("a",()->{started.countDown();waitFor(release);return 1;});
            waitFor(started);
            var repeat=builds.submit("a",()->2);
            var other=builds.submit("b",()->3);
            assertThat(other.get(5,TimeUnit.SECONDS)).isEqualTo(3);
            assertThat(repeat).isNotDone();
            release.countDown();
            assertThat(first.get(5,TimeUnit.SECONDS)).isOne();
            assertThat(repeat.get(5,TimeUnit.SECONDS)).isEqualTo(2);
        } finally {release.countDown();}
    }

    @Test void failuresReleaseTheLaneAndShutdownCompletesQueuedRequests() throws Exception {
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var builds=new FilterBuildScheduler(1)) {
            var failed=builds.submit("a",()->{throw new IllegalArgumentException("invalid");});
            var active=builds.submit("a",()->{started.countDown();waitFor(release);return 1;});
            assertThatThrownBy(()->FilterBuildScheduler.await(failed)).isInstanceOf(IllegalArgumentException.class);
            waitFor(started);
            var sameRun=builds.submit("a",()->2);
            var differentRun=builds.submit("b",()->3);
            builds.close();
            for(var future:List.of(sameRun,differentRun))
                assertThatThrownBy(()->future.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
            assertThatThrownBy(()->active.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
            assertThatThrownBy(()->builds.submit("c",()->4)).isInstanceOf(ApiException.class);
        } finally {release.countDown();}
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void aFullQueueStopsAdmissionOnShutdownOrInterruption(boolean interruptCaller) throws Exception {
        var release=new CountDownLatch(1);
        var full=new CountDownLatch(1);
        try(var builds=new FilterBuildScheduler(1)) {
            builds.submit("a",()->{waitFor(release);return 0;});
            var call=new FutureTask<>(()->{
                for(int i=1;i<64;i++)builds.submit("a",()->1);
                full.countDown();
                return builds.submit("a",()->2);
            });
            var caller=new Thread(call);
            caller.start();
            waitFor(full);
            if(interruptCaller)caller.interrupt();else builds.close();
            assertThatThrownBy(()->call.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
        } finally {release.countDown();}
    }

    @Test void interruptedBatchReturnsUnavailableAndRetryCanRecoverTheAcceptedWork() throws Exception {
        var fixture=new RuleApiTest();
        fixture.setup(MetadataDbType.GAUSSDB);
        String rule=fixture.create("all","1=1","ROW",List.of());
        var batch=new SavedFilters.Batch(RuleApiTest.id(),List.of(fixture.runId),List.of(rule));
        var slowStarted=new CountDownLatch(1);
        var releaseSlow=new CountDownLatch(1);
        var source=observeScans(fixture.jdbc.getDataSource(),slowStarted,releaseSlow,new CountDownLatch(1));
        var clock=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
        try(var store=new FilterStore(source,MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),clock,1,1)) {
            var filters=new SavedFilters(store,new DifferenceRules(store));
            var call=new FutureTask<>(()->filters.batch(batch));
            var caller=new Thread(call);
            caller.start();
            try {
                waitFor(slowStarted);
                caller.interrupt();
                assertThatThrownBy(()->call.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class)
                    .cause().extracting("code").isEqualTo("FILTER_BUILD_UNAVAILABLE");
            } finally {releaseSlow.countDown();}
            assertThat(filters.batch(batch).completedCount()).isOne();
            assertThat(fixture.count("RUN")).isOne();
        }
    }

    @Test void completedViewsAndRequestReplaysBypassAnOccupiedWorker() throws Exception {
        var fixture=new RuleApiTest();
        fixture.setup(MetadataDbType.GAUSSDB);
        String rule=fixture.postJson(RuleApiTest.RULES,fixture.draft("both","1=1","ROW",List.of(),List.of(1,2)),201).path("ruleId").asText();
        var request=new SavedFilters.Apply(RuleApiTest.id(),List.of(rule));
        var clock=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
        var dialect=MetadataSqlDialect.forType(MetadataDbType.GAUSSDB);
        var base=fixture.jdbc.getDataSource();
        String current,manual;
        try(var seed=new FilterStore(base,dialect,clock,1,1)) {
            var filters=new SavedFilters(seed,new DifferenceRules(seed));
            current=filters.current(fixture.otherId,false).requireSummary().filterId();
            manual=filters.apply(fixture.otherId,request).filterId();
        }
        var slowStarted=new CountDownLatch(1);
        var releaseSlow=new CountDownLatch(1);
        var requests=Executors.newFixedThreadPool(2);
        try(var store=new FilterStore(observeScans(base,slowStarted,releaseSlow,new CountDownLatch(1)),dialect,clock,1,1)) {
            var filters=new SavedFilters(store,new DifferenceRules(store));
            var slow=requests.submit(()->filters.current(fixture.runId,false));
            waitFor(slowStarted);
            try {
                var replay=requests.submit(()->List.of(filters.current(fixture.otherId,false).requireSummary().filterId(),
                    filters.apply(fixture.otherId,request).filterId()));
                assertThat(replay.get(5,TimeUnit.SECONDS)).containsExactly(current,manual);
                assertThat(slow.isDone()).isFalse();
            } finally {releaseSlow.countDown();}
            assertThat(slow.get(5,TimeUnit.SECONDS).state()).isEqualTo("READY");
        } finally {releaseSlow.countDown();requests.shutdownNow();}
    }

    @Test void freshBatchCommitsFastArchiveBeforeSlowArchiveAndReplaysInRequestOrder() throws Exception {
        var fixture=new RuleApiTest();
        fixture.setup(MetadataDbType.GAUSSDB);
        String rule=fixture.postJson(RuleApiTest.RULES,fixture.draft("both","1=1","ROW",List.of(),List.of(1,2)),201).path("ruleId").asText();
        var batch=new SavedFilters.Batch(RuleApiTest.id(),List.of(fixture.runId,fixture.otherId),List.of(rule));
        var slowStarted=new CountDownLatch(1);
        var releaseSlow=new CountDownLatch(1);
        var fastCommitted=new CountDownLatch(1);
        var source=observeScans(fixture.jdbc.getDataSource(),slowStarted,releaseSlow,fastCommitted);
        var clock=Clock.fixed(Instant.parse("2026-12-01T04:00:00Z"),ZoneId.of("Asia/Shanghai"));
        var requests=Executors.newSingleThreadExecutor();
        try(var store=new FilterStore(source,MetadataSqlDialect.forType(MetadataDbType.GAUSSDB),clock,1,2)) {
            var filters=new SavedFilters(store,new DifferenceRules(store));
            var call=requests.submit(()->filters.batch(batch));
            waitFor(slowStarted);
            waitFor(fastCommitted);
            assertThat(call.isDone()).isFalse();
            assertThat(fixture.jdbc.queryForList("SELECT ARCHIVE_RUN_ID FROM TSS_BCOMP_FILTER_RUN_NEW",String.class))
                .containsExactly(fixture.otherId);
            releaseSlow.countDown();
            var result=call.get(5,TimeUnit.SECONDS);
            assertThat(result.items()).extracting(SavedFilters.BatchItem::runId).containsExactly(fixture.runId,fixture.otherId);
            assertThat(result.completedCount()).isEqualTo(2);
            assertThat(filters.batch(batch)).isEqualTo(result);
            assertThat(fixture.count("RUN")).isEqualTo(2);
            assertThat(fixture.jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FILTER_RUN_NEW WHERE REQUEST_ID=?",Long.class,batch.requestId())).isOne();
        } finally {releaseSlow.countDown();requests.shutdownNow();}
    }

    private static DataSource observeScans(DataSource base,CountDownLatch slowStarted,CountDownLatch releaseSlow,CountDownLatch fastCommitted) {
        return new DelegatingDataSource(base) {
            @Override public Connection getConnection() throws SQLException {
                Connection connection=super.getConnection();
                boolean[] scannedFast={false};
                return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                    if(method.getName().equals("prepareStatement")) {
                        String sql=args[0].toString();
                        if(sql.contains("FROM TSS_BCOMP_FD_1\n")) {slowStarted.countDown();waitFor(releaseSlow);}
                        if(sql.contains("FROM TSS_BCOMP_FD_2\n")) {waitFor(slowStarted);scannedFast[0]=true;}
                    }
                    try {
                        Object value=method.invoke(connection,args);
                        if(method.getName().equals("commit") && scannedFast[0])fastCommitted.countDown();
                        return value;
                    } catch(InvocationTargetException error){throw error.getCause();}
                });
            }
        };
    }

    private static void waitFor(CountDownLatch latch) {
        try {assertThat(latch.await(8,TimeUnit.SECONDS)).isTrue();}
        catch(InterruptedException error) {Thread.currentThread().interrupt();throw new IllegalStateException(error);}
    }
}
