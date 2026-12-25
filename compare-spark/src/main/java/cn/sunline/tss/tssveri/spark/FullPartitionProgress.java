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
    private final boolean timingEnabled;
    private long executeStarted, executeFinished, commitStarted;
    private long executeNanos, commitNanos;
    private String operation = "CONNECT_METADATA";

    FullPartitionProgress(String run, int partition, long attempt) {
        this(run, partition, attempt, false);
    }

    FullPartitionProgress(String run, int partition, long attempt, boolean timingEnabled) {
        this.run = run;
        this.partition = partition;
        this.attempt = attempt;
        this.timingEnabled = timingEnabled;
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
        boolean first = committedRows == 0;
        long beforeLog = first ? System.nanoTime() : 0;
        if (first) event("START", beforeLog);
        if (!timingEnabled) return;
        if ("EXECUTE_BATCH".equals(operation)) {
            executeStarted = System.nanoTime();
        } else if ("COMMIT_BATCH".equals(operation)) {
            commitStarted = System.nanoTime();
            // Exclude the first COMMIT_BATCH log from both JDBC intervals.
            executeFinished = first ? beforeLog : commitStarted;
        }
    }

    void committed(int count) {
        long now = System.nanoTime();
        if (timingEnabled) {
            executeNanos += executeFinished - executeStarted;
            commitNanos += now - commitStarted;
        }
        committedRows += count;
        progress(now);
    }

    long executeNanos() { return executeNanos; }

    long commitNanos() { return commitNanos; }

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
