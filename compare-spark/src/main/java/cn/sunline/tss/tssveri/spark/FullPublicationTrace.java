package cn.sunline.tss.tssveri.spark;

import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Driver-side phase timings for the existing full-sample transaction. */
@Slf4j
final class FullPublicationTrace {
    private final String runId;
    private String phase;
    private long started;

    FullPublicationTrace(String runId) {
        this.runId = runId;
    }

    void start(String next) {
        if (runId == null) return;
        done();
        phase = next;
        started = System.nanoTime();
        log.info("fullSample runId={} phase={} state=START", runId, phase);
    }

    void done() {
        if (phase == null) return;
        log.info("fullSample runId={} phase={} state=DONE elapsedMs={}", runId, phase, elapsedMs());
        phase = null;
    }

    void failed(Throwable error) {
        if (phase == null) return;
        log.error("fullSample runId={} phase={} state=FAILED elapsedMs={} diagnostic={}",
            runId, phase, elapsedMs(), SparkFailureDiagnostics.summary(error));
        phase = null;
    }

    void countMismatch(int partition, long attempt, long[] expected, long[] stored) {
        log.warn("fullSample runId={} phase=VERIFY_STAGE_COUNTS partition={} attempt={} "
                + "countsOrder=onlyDestination,onlyOrigin,different,duplicateOrigin,duplicateDestination expected={} stored={}",
            runId, partition, attempt, Arrays.toString(expected), Arrays.toString(stored));
    }

    private long elapsedMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
