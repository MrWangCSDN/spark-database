package cn.sunline.tss.tssveri.spark;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class FullPartitionProgressTest {
    private static final String STAGE_TABLE = """
        CREATE TABLE TSS_BCOMP_FULL_STAGE_NEW (RUN_ID VARCHAR, PART_ID INT, ATTEMPT_ID BIGINT, LOCAL_NO BIGINT CHECK (LOCAL_NO<=110),
            LINE_RESULT VARCHAR, COMP_INDEX_STR VARCHAR, DETAIL_JSON VARCHAR, PATTERN_ID VARCHAR, FIELDS_JSON VARCHAR,
            ORIGIN_ROW_JSON VARCHAR, DESTINATION_ROW_JSON VARCHAR)
        """;
    private final Logger logger=(Logger)LogManager.getLogger(FullPartitionProgress.class);
    private final List<String> messages=new ArrayList<>();
    private final AbstractAppender appender=new AbstractAppender("stage-progress",null,null,true,Property.EMPTY_ARRAY) {
        @Override public void append(LogEvent event) {
            assertNull(event.getThrown());
            messages.add(event.getMessage().getFormattedMessage());
        }
    };
    private Level previous;

    @BeforeEach void capture() {
        org.slf4j.LoggerFactory.getLogger(FullPartitionProgress.class);
        previous=logger.getLevel();
        appender.start(); logger.addAppender(appender); logger.setLevel(Level.INFO);
    }

    @AfterEach void detach() {
        logger.removeAppender(appender); appender.stop(); logger.setLevel(previous);
    }

    @Test void matchingGroupsReportProgressWithoutStagedDifferencesAndRespectTimeLimit() {
        var progress=new FullPartitionProgress("run-42",2,7);
        long now=System.nanoTime();
        progress.starting("COMPARE");
        progress.comparing(980);
        progress.progress(now+TimeUnit.SECONDS.toNanos(31));
        progress.progress(now+TimeUnit.SECONDS.toNanos(32));
        progress.progress(now+TimeUnit.SECONDS.toNanos(62));
        progress.done();
        assertEquals(4,messages.size());
        assertEquals(2,messages.stream().filter(text->text.contains("state=PROGRESS")).count());
        assertTrue(messages.get(1).contains("partition=2 attempt=7 operation=COMPARE groupsCompared=1 matchedRows=980 committedRows=0"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void timesOnlyCommittedBatchesWithoutExtraProgressLogs(boolean enabled) throws Exception {
        var progress = new FullPartitionProgress("timing", 0, 1, enabled);
        try (var c = DriverManager.getConnection("jdbc:h2:mem:stage_timing"); var setup = c.createStatement()) {
            setup.execute(STAGE_TABLE);
            var row = SampleRow.of("key", "3", List.of("field"), new String[]{"value"}, null, List.of());
            try (var writer = new FullDifferenceStage.Writer(c, progress, 3)) {
                writer.append(row, null, 5);
                long execute = progress.executeNanos();
                long commit = progress.commitNanos();
                assertEquals(enabled, execute > 0);
                assertEquals(enabled, commit > 0);
                writer.flush();
                assertEquals(enabled, progress.executeNanos() > execute);
                assertEquals(enabled, progress.commitNanos() > commit);
                execute = progress.executeNanos();
                commit = progress.commitNanos();
                writer.flush();
                assertEquals(execute, progress.executeNanos());
                assertEquals(commit, progress.commitNanos());
            }
        }
        progress.done();
        assertEquals(3, messages.size());
        assertTrue(messages.get(2).contains("committedRows=5 "));
    }

    @Test void failedCommitExcludesTheEntireUnconfirmedBatch() {
        var progress = new FullPartitionProgress("failed-commit", 0, 1, true);
        progress.batchOperation("EXECUTE_BATCH");
        progress.batchOperation("COMMIT_BATCH");
        progress.failed(new SQLException("unconfirmed", "08007"));

        assertEquals(0, progress.executeNanos());
        assertEquals(0, progress.commitNanos());
        assertTrue(messages.get(2).contains("operation=COMMIT_BATCH groupsCompared=0 matchedRows=0 committedRows=0"));
    }

    @Test void writerTimingsComeFromOneWinningPartitionRatherThanAddingParallelTimes() {
        var timing=new ComparisonTiming(System.nanoTime(),true);
        var first=new FullDifferenceStage.PartitionManifest(0,10);
        first.executeNanos=TimeUnit.MILLISECONDS.toNanos(80);
        first.commitNanos=TimeUnit.MILLISECONDS.toNanos(10);
        var second=new FullDifferenceStage.PartitionManifest(1,22);
        second.executeNanos=TimeUnit.MILLISECONDS.toNanos(45);
        second.commitNanos=TimeUnit.MILLISECONDS.toNanos(60);
        timing.writers(List.of(first,second));
        String summary=timing.summary();
        assertTrue(summary.contains("writerPartition=1 writerJdbcMaxMs=105 writerExecuteMs=45 writerCommitMs=60"),summary);
    }

    @ParameterizedTest
    @ValueSource(ints = {60, 100})
    void failedBatchDoesNotIncludeUnconfirmedRowsOrLeakApplicationSqlOrData(int batchSize) throws Exception {
        var progress=new FullPartitionProgress("run-failed",0,8,true);
        try(var c=DriverManager.getConnection("jdbc:h2:mem:stage_progress");var setup=c.createStatement()) {
            setup.execute(STAGE_TABLE);
            var row=SampleRow.of("secret-key","3",List.of("field"),new String[]{"secret-value"},null,List.of());
            SQLException failure;
            try(var writer=new FullDifferenceStage.Writer(c,progress,batchSize)) {
                writer.append(row,null,batchSize);
                long execute = progress.executeNanos();
                long commit = progress.commitNanos();
                failure=assertThrows(SQLException.class,()->writer.append(row,null,200-batchSize));
                assertEquals(execute, progress.executeNanos());
                assertEquals(commit, progress.commitNanos());
            }
            progress.failed(failure);
            try(var result=setup.executeQuery("SELECT COUNT(*) FROM TSS_BCOMP_FULL_STAGE_NEW")) {
                result.next();assertEquals(batchSize,result.getLong(1));
            }
        }
        assertTrue(messages.stream().anyMatch(text->text.contains("state=FAILED partition=0 attempt=8 operation=EXECUTE_BATCH")
                && text.contains("committedRows="+batchSize+" ") && text.contains("SQLSTATE=")));
        for(String message:messages) {
            assertFalse(message.contains("secret-"));
            assertFalse(message.contains("INSERT"));
        }
    }
}
