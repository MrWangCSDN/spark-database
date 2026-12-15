package cn.sunline.tss.tssveri.spark;

import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Use the same transaction boundaries for the driver summary and the existing full-sample log. */
@Slf4j
final class FullPublicationTrace {
    private final String runId;
    private final ComparisonTiming timing;
    private String phase;
    private long started;

    FullPublicationTrace(String runId, ComparisonTiming timing) {
        this.runId = runId;
        this.timing = timing;
    }

    void start(String next) {
        if (runId == null && !timing.enabled()) return;
        done();
        phase = next;
        started = System.nanoTime();
        if (runId != null) log.info("fullSample runId={} phase={} state=START", runId, phase);
    }

    void done() {
        if (phase == null) return;
        long elapsed = record();
        if (runId != null) log.info("fullSample runId={} phase={} state=DONE elapsedMs={}", runId, phase, elapsed);
        phase = null;
    }

    void failed(Throwable error) {
        if (phase == null) return;
        long elapsed = record();
        if (runId != null) log.error("fullSample runId={} phase={} state=FAILED elapsedMs={} diagnostic={}",
            runId, phase, elapsed, SparkFailureDiagnostics.summary(error));
        phase = null;
    }

    void countMismatch(int partition, long attempt, long[] expected, long[] stored) {
        log.warn("fullSample runId={} phase=VERIFY_STAGE_COUNTS partition={} attempt={} "
                + "countsOrder=onlyDestination,onlyOrigin,different,duplicateOrigin,duplicateDestination expected={} stored={}",
            runId, partition, attempt, Arrays.toString(expected), Arrays.toString(stored));
    }

    private long record() {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String key = switch (phase) {
            case "LOCK_TASK" -> "lockTaskMs";
            case "LOCK_DAILY_RESULT" -> "lockResultMs";
            case "WRITE_DAILY_SUMMARY" -> "writeSummaryMs";
            case "WRITE_SAMPLES" -> "writeSamplesMs";
            case "VERIFY_STAGE_COUNTS" -> "verifyStageMs";
            case "COPY_TO_ARCHIVE" -> "copyToArchiveMs";
            case "WRITE_FIELD_PATTERNS" -> "writeFieldPatternsMs";
            case "COMMIT_PUBLICATION" -> "commitPublicationMs";
            case "ROLLBACK_PUBLICATION" -> "rollbackPublicationMs";
            default -> null;
        };
        if (key != null) timing.value(key, elapsed);
        return elapsed;
    }
}
