package cn.sunline.tss.tssveri.spark;

import org.apache.spark.SparkContext;
import org.apache.spark.scheduler.SparkListener;
import org.apache.spark.scheduler.SparkListenerStageCompleted;

import java.util.concurrent.TimeUnit;

/** One table on the driver. Never capture this object in a Spark transformation. */
final class ComparisonTiming {
    static final String ENABLED_KEY = "spark.compare.timing.enabled";
    private final long started;
    private long since;
    private String current = "init";
    private String failedAt;
    private final StringBuilder phases = new StringBuilder();
    private final StringBuilder details = new StringBuilder();
    private StagePeaks peaks;
    private boolean enabled;

    ComparisonTiming(long started, boolean enabled) {
        this.started = since = started;
        this.enabled = enabled;
    }

    boolean enabled() { return enabled; }
    void disable() { enabled = false; }

    void next(String name) {
        if (!enabled) return;
        long now = System.nanoTime();
        phases.append(' ').append(current).append("Ms=").append(millis(now - since));
        since = now;
        current = name;
    }

    void failed() {
        if (failedAt == null) failedAt = current;
    }

    void value(String name, long value) {
        if (enabled) details.append(' ').append(name).append('=').append(value);
    }

    void observe(SparkContext context, int origin, int destination, int grouped) {
        if (!enabled) return;
        try {
            peaks = new StagePeaks(origin, destination, grouped);
            context.addSparkListener(peaks);
        } catch (RuntimeException unavailable) {
            // An unavailable listener must not prevent comparison or publication.
            peaks = null;
        }
    }

    void writers(Iterable<FullDifferenceStage.PartitionManifest> manifests) {
        if (!enabled) return;
        FullDifferenceStage.PartitionManifest slowest = null;
        for (var part : manifests) {
            if (slowest == null || part.executeNanos + part.commitNanos > slowest.executeNanos + slowest.commitNanos) {
                slowest = part;
            }
        }
        if (slowest != null) {
            value("writerPartition", slowest.partition);
            value("writerJdbcMaxMs", millis(slowest.executeNanos + slowest.commitNanos));
            value("writerExecuteMs", millis(slowest.executeNanos));
            value("writerCommitMs", millis(slowest.commitNanos));
        }
    }

    String summary() {
        next(null);
        if (peaks != null) peaks.appendTo(details);
        return (failedAt == null ? "state=DONE" : "state=FAILED failedAt=" + failedAt)
            + " totalMs=" + millis(since - started) + phases + details;
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    // StageInfo includes narrow ancestors. Identify the JDBC pipelines by RDD id, never SQL or stage text.
    // One Spark event thread writes the four peaks. After session close, read only what has arrived.
    private static final class StagePeaks extends SparkListener {
        private final int origin, destination, grouped;
        private volatile Peak readA, readB, shuffle, group;

        StagePeaks(int origin, int destination, int grouped) {
            this.origin = origin;
            this.destination = destination;
            this.grouped = grouped;
        }

        @Override public void onStageCompleted(SparkListenerStageCompleted event) {
            var stage = event.stageInfo();
            if (stage.failureReason().isDefined() || stage.submissionTime().isEmpty()
                    || stage.completionTime().isEmpty()) return;
            long ms = (long) stage.completionTime().get() - (long) stage.submissionTime().get();
            if (ms < 0) return;
            var rdds = stage.rddInfos().iterator();
            while (rdds.hasNext()) {
                int id = rdds.next().id();
                if (id == origin) {
                    readA = peak(readA, ms, stage.stageId());
                    return;
                }
                if (id == destination) {
                    readB = peak(readB, ms, stage.stageId());
                    return;
                }
                if (id == grouped) {
                    group = peak(group, ms, stage.stageId());
                    return;
                }
            }
            if (stage.shuffleDepId().isDefined()) shuffle = peak(shuffle, ms, stage.stageId());
        }

        private record Peak(long ms, int id) {}

        private static Peak peak(Peak previous, long ms, int id) {
            return previous == null || previous.ms < ms ? new Peak(ms, id) : previous;
        }

        void appendTo(StringBuilder out) {
            append(out, "readAStage", readA);
            append(out, "readBStage", readB);
            append(out, "shuffleStageMax", shuffle);
            append(out, "groupStageMax", group);
        }

        private static void append(StringBuilder out, String label, Peak peak) {
            if (peak == null) return;
            out.append(' ').append(label).append("Ms=").append(peak.ms)
                .append(' ').append(label).append("Id=").append(peak.id);
        }
    }
}
