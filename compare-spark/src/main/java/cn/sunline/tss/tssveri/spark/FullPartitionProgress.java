package cn.sunline.tss.tssveri.spark;

import lombok.extern.slf4j.Slf4j;
import java.util.concurrent.TimeUnit;

/** Executor-local telemetry for a single staging attempt. Only confirmed JDBC commits count. */
@Slf4j
final class FullPartitionProgress {
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(30);
    final String run;
    final int partition;
    final long attempt;
    private final long started = System.nanoTime();
    private long lastReport = started;
    private long groupsCompared, matchedRows, committedRows;
    private String operation = "CONNECT_METADATA";

    FullPartitionProgress(String run, int partition, long attempt) {
        this.run = run;
        this.partition = partition;
        this.attempt = attempt;
    }

    void starting(String operation) {
        this.operation = operation;
        event("START", System.nanoTime());
    }

    void operation(String operation) {
        this.operation = operation;
    }

    void comparing(long matched) {
        groupsCompared++;
        matchedRows += matched;
        progress(System.nanoTime());
    }

    void batchOperation(String operation) {
        this.operation = operation;
        // The first batch exposes an initial blocked write or commit without logging every batch.
        if (committedRows == 0) event("START", System.nanoTime());
    }

    void committed(int count) {
        committedRows += count;
        progress(System.nanoTime());
    }

    void progress(long now) {
        if (now - lastReport >= INTERVAL) {
            lastReport = now;
            event("PROGRESS", now);
        }
    }

    void done() {
        event("DONE", System.nanoTime());
    }

    private void event(String state, long now) {
        log.info("fullSample runId={} phase=STAGE_PARTITION state={} partition={} attempt={} operation={} groupsCompared={} matchedRows={} committedRows={} elapsedMs={}",
            run, state, partition, attempt, operation, groupsCompared, matchedRows, committedRows, TimeUnit.NANOSECONDS.toMillis(now - started));
    }

    void failed(Throwable error) {
        log.error("fullSample runId={} phase=STAGE_PARTITION state=FAILED partition={} attempt={} operation={} groupsCompared={} matchedRows={} committedRows={} elapsedMs={} diagnostic={}",
            run, partition, attempt, operation, groupsCompared, matchedRows, committedRows, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
            SparkFailureDiagnostics.summary(error));
    }
}
