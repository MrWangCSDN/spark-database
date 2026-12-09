package cn.sunline.tss.compare.storage;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class ArchiveStorageStackTraceTest {
    @Test void showsFramesCausesSuppressedAndChainedSqlErrorsWithoutTheirMessages() {
        var root = new SQLException("private-failure: jdbc:postgresql://site/db", "HY000", 7);
        var frames = new StackTraceElement[45];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = new StackTraceElement("archive.Validator", "check", "Validator.java", i + 1);
        }
        root.setStackTrace(frames);
        root.initCause(new IllegalStateException("private-failure: password=value"));
        root.addSuppressed(new IllegalArgumentException("private-failure: select * from private_table"));
        root.setNextException(new java.sql.SQLTimeoutException("private-failure: business value", "57014", 23));

        assertThat(ArchiveStorageStackTrace.format(root))
                .contains("java.sql.SQLException", "at archive.Validator.check(Validator.java:1)",
                        "at archive.Validator.check(Validator.java:45)", "Caused by: java.lang.IllegalStateException",
                        "Suppressed: java.lang.IllegalArgumentException",
                        "java.sql.SQLException sqlState=HY000 vendorCode=7",
                        "Next SQLException: java.sql.SQLTimeoutException sqlState=57014 vendorCode=23")
                .doesNotContain("private-failure", "jdbc:", "password", "select *", "business value");
    }

    @Test void rejectsUntrustedFrameMetadataAndHandlesSharedOrCyclicCauses() {
        var root = new SQLException("secret");
        var next = new SQLException("secret", "FORGED\nSQLSTATE");
        root.setStackTrace(new StackTraceElement[]{new StackTraceElement("fake\nFORGED", "password=value",
                "jdbc:postgresql://private", 38)});
        root.setNextException(next);
        next.initCause(root);
        assertThat(ArchiveStorageStackTrace.format(root))
                .contains("java.sql.SQLException", "Next SQLException:", "already shown")
                .doesNotContain("FORGED", "password", "jdbc:", "secret");
    }

    @Test void marksTruncationAndBoundsTotalCharactersForLargeFailures() {
        var root = new SQLException();
        var frames = new StackTraceElement[500];
        Arrays.fill(frames, new StackTraceElement("archive." + "X".repeat(200), "check", "Validator.java", 21));
        root.setStackTrace(frames);
        for (int i = 0; i < 40; i++) root.addSuppressed(new SQLException("secret"));
        String trace = ArchiveStorageStackTrace.format(root);
        assertThat(trace).contains("truncated").doesNotContain("secret").hasSizeLessThanOrEqualTo(32 * 1024);
    }
}
