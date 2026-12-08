package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.result.DailyResultRepository.QueryTarget;
import cn.sunline.tss.compare.result.ReadOnlyRecordQuery.RunningQuery;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
final class RecordQueryService implements AutoCloseable {
    private static final int CONCURRENCY = 4;
    private final DailyResultRepository repository;
    private final ReadOnlyRecordQuery runner;
    private final long queryTimeoutNanos;
    private final long totalTimeoutNanos;
    private final Semaphore slots = new Semaphore(CONCURRENCY);
    private final ThreadPoolExecutor queries = pool("record-query-jdbc",false);
    private final ThreadPoolExecutor canceller = pool("record-query-cancel",true);
    private final ThreadPoolExecutor metadata = pool("record-query-metadata",true);

    @Autowired
    RecordQueryService(DailyResultRepository repository,ReadOnlyRecordQuery runner) {
        this(repository,runner,Duration.ofSeconds(ReadOnlyRecordQuery.QUERY_SECONDS),Duration.ofSeconds(15));
    }

    RecordQueryService(DailyResultRepository repository,ReadOnlyRecordQuery runner,Duration queryTimeout,Duration totalTimeout) {
        this.repository=repository;
        this.runner=runner;
        this.queryTimeoutNanos=queryTimeout.toNanos();
        this.totalTimeoutNanos=totalTimeout.toNanos();
    }

    record Request(String version,String type,long sampleNo,ReadOnlyRecordQuery.FieldScope scope,String filterId) {}
    record Key(String name,String label) {}
    record DecimalFields(List<String> origin,List<String> destination) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Context(boolean available,String unavailableReason,List<Key> keys,String originSql,String destinationSql,DecimalFields decimalFields) {}

    Context context(long index,String date,String version) {
        return context(repository.queryRun(index,date,version));
    }

    Context archiveContext(String runId) { return context(repository.archives().queryRun(runId)); }

    private Context context(DailyResultRepository.QueryRun run) {
        var context=run.context();
        if (context==null) return new Context(false,RecordQuerySnapshot.unavailableReason(),List.of(),null,null,null);
        var keys=context.keys().stream().map(field -> new Key(field.name(),field.label())).toList();
        boolean expired="1".equals(run.summary().detailsExpired());
        var decimals=new DecimalFields(context.decimalFields(true),context.decimalFields(false));
        return new Context(!expired,expired?"此结果的差异样本已过期":null,keys,context.origin().sql(),context.destination().sql(),decimals);
    }

    RecordQueryResponse query(long index,String date,Request request) {
        return query(request,()->repository.recordQueryData(index,date,request.version(),request.type(),request.sampleNo(),request.filterId()),
            ()->{repository.requireCurrentQueryRun(index,date,request.version());return null;});
    }

    RecordQueryResponse archiveQuery(String runId,Request request) {
        return query(request,()->repository.archives().recordQueryData(runId,request.type(),request.sampleNo(),request.filterId()),
            ()->{repository.archives().requireArchive(runId);return null;});
    }

    private RecordQueryResponse query(Request request,Callable<DailyResultRepository.QueryData> load,Callable<Void> check) {
        long deadline=System.nanoTime()+totalTimeoutNanos;
        int pending="4".equals(request.type())?2:1;
        if (!slots.tryAcquire(pending)) throw busy();
        var jobs=new ArrayList<Job>(2);
        try {
            var data=readMetadata(deadline,load);
            for (var target:data.targets()) {
                var source=target.origin()?data.context().origin():data.context().destination();
                if (!matches(target.database(),source.fingerprint()))
                    throw ApiException.conflict("QUERY_CONTEXT_CHANGED","核对连接的端点已变更，请重新核对");
            }
            long queryDeadline=Math.min(deadline,System.nanoTime()+queryTimeoutNanos);
            String queriedAt=Instant.now().toString();
            for (var target:data.targets()) {
                var job=new Job(target,new RunningQuery(queryDeadline),new CompletableFuture<>());
                queries.execute(()-> {
                    try {
                        job.result().complete(runner.run(target,data.context(),data.sample(),request.type(),request.scope(),job.running()));
                    } finally {
                        slots.release();
                    }
                });
                jobs.add(job);
                pending--;
            }
            var sides=new ArrayList<RecordQueryResponse.Side>(jobs.size());
            for (var job:jobs) sides.add(await(job,queryDeadline));
            readMetadata(deadline,check);
            return new RecordQueryResponse(queriedAt,request.scope()==ReadOnlyRecordQuery.FieldScope.PHYSICAL,
                request.scope()==ReadOnlyRecordQuery.FieldScope.QUERY,List.copyOf(sides));
        } catch (RejectedExecutionException error) {
            throw busy();
        } finally {
            slots.release(pending);
            for (var job:jobs) {
                if (!job.result().isDone()) cancel(job);
            }
        }
    }

    private <T> T readMetadata(long deadline,Callable<T> operation) {
        var future=metadata.submit(operation);
        try {
            return future.get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            throw requestTimeout();
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw requestTimeout();
        } catch (ExecutionException error) {
            if (error.getCause() instanceof ApiException apiError) throw apiError;
            if (error.getCause() instanceof org.springframework.dao.QueryTimeoutException) throw requestTimeout();
            throw ApiException.internal("QUERY_CONTEXT_UNAVAILABLE","读取记录回查快照失败",null);
        }
    }

    private record Job(QueryTarget target,RunningQuery running,CompletableFuture<RecordQueryResponse.Side> result) {}

    private RecordQueryResponse.Side await(Job job,long deadline) {
        try {
            return job.result().get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            cancel(job);
            return job.running().failed(job.target(),QueryFailure.timeout());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw requestTimeout();
        } catch (ExecutionException error) {
            return job.running().failed(job.target(),new QueryFailure("QUERY_FAILED","此侧数据库查询失败"));
        }
    }

    private void cancel(Job job) {
        if (!job.running().markCancelled()) return;
        try { canceller.execute(job.running()::cancelJdbc); }
        catch (RejectedExecutionException ignored) { /* JDBC and worker deadlines still apply. */ }
    }

    private static boolean matches(Database database,String expected) {
        if (database==null || database.driver()==null || database.url()==null || database.user()==null) return false;
        String endpoint=database.driver()+"\n"+database.url()+"\n"+database.user();
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(endpoint.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).equals(expected);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Missing SHA-256",impossible);
        }
    }

    private static ThreadPoolExecutor pool(String name,boolean direct) {
        ThreadFactory threads=task->{
            var thread=new Thread(task,name);
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(CONCURRENCY,CONCURRENCY,30,TimeUnit.SECONDS,
            direct?new SynchronousQueue<>():new ArrayBlockingQueue<>(CONCURRENCY),threads);
    }

    private static ApiException busy() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS,"QUERY_BUSY","记录回查并发已满，请稍后重试");
    }

    private static ApiException requestTimeout() {
        return new ApiException(HttpStatus.GATEWAY_TIMEOUT,"QUERY_TIMEOUT","记录回查已超时");
    }

    @PreDestroy
    @Override public void close() {
        queries.shutdownNow();
        canceller.shutdownNow();
        metadata.shutdownNow();
    }
}
