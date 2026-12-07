package cn.sunline.tss.tssveri.spark;

import cn.sunline.tss.compare.storage.FullSampleTables;
import org.h2.tools.RunScript;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FullDifferenceStageTest {
    private static final DailyResultPublisher.Context CONTEXT=new DailyResultPublisher.Context("table","domain",1L,"A",2L,"B");

    private static String[] task(Connection c,String batch) throws SQLException {
        String[] args=new String[21];
        args[6]="1";args[7]="20261126";args[8]=batch;args[9]="A";args[20]="20261126";
        try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) VALUES(1,'20261126',?,'A','2')")) {
            ps.setString(1,batch);ps.executeUpdate();
        }
        return args;
    }

    private static void schema(Connection c,String url) throws Exception {
        try(var reader=Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) { RunScript.execute(c,reader); }
        try(var setup=DriverManager.getConnection(url)) {
            FullSampleTables.ensure(setup,1);
        }
    }

    private static long scalar(Connection c,String sql) throws SQLException {
        try(var ps=c.createStatement();var rs=ps.executeQuery(sql)) { assertTrue(rs.next());return rs.getLong(1); }
    }

    private static SampleRow row(String key,String type,String field) {
        return SampleRow.of(key,type,List.of(field),new String[]{"A"},new String[]{"B"},List.of(field));
    }

    @Test void validatesBatchSizeAtBothBoundaries() {
        assertEquals(1, FullDifferenceStage.parseBatchSize("1"));
        assertEquals(10_000, FullDifferenceStage.parseBatchSize("10000"));
        for (String invalid : List.of("0", "10001", "-1", "", "1.5", "invalid", "999999999999")) {
            assertThrows(IllegalArgumentException.class, () -> FullDifferenceStage.parseBatchSize(invalid));
        }
    }

    @Test void commitsConfiguredPhysicalRowBatchesThenFlushesRemainingRows() throws Exception {
        String url = "jdbc:h2:mem:batch_" + UUID.randomUUID();
        try (var observer = DriverManager.getConnection(url); var executor = DriverManager.getConnection(url)) {
            schema(observer, url);
            String run = UUID.randomUUID().toString();
            FullDifferenceStage.start(observer, run, task(observer, "batch-size"));
            var progress = new FullPartitionProgress(run, 0, 1);
            String count = "SELECT COUNT(*) FROM TSS_BCOMP_FULL_STAGE_NEW";
            try (var writer = new FullDifferenceStage.Writer(executor, progress, 3)) {
                var sample = row("key", "4", "f");
                var pattern = new FieldPattern(List.of("f"));
                writer.append(sample, pattern, 2);
                assertEquals(0, scalar(observer, count));
                writer.append(sample, pattern, 5);
                assertEquals(6, scalar(observer, count));
                writer.flush();
                assertEquals(7, scalar(observer, count));
            }
        }
    }

    private static String publishDifference(Connection driver,String url,String batch) throws Exception {
        String[] args=task(driver,batch);
        String run=UUID.randomUUID().toString();
        FullDifferenceStage.start(driver,run,args);
        var winner=new FullDifferenceStage.PartitionManifest(0,1);
        try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,0,1)) {
            writer.append(row(batch,"4","f"),new FieldPattern(List.of("f")),1,new String[]{"A"},new String[]{"B"});
            writer.flush();
        }
        winner.totals.countDifference("4",List.of("f"),1);
        DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1);
        FullDifferenceStage.remove(driver,run);
        return run;
    }

    private static void legacyArchive(Connection c) throws SQLException {
        try(var ps=c.createStatement()) {
            ps.execute("""
                INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,
                    ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,
                    DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,FULL_ARCHIVE_VERSION)
                VALUES(1,'20261126','legacy','20261126','legacy','A',1,0,0,1,0,0,-1,1,0,0,'20261126090000',1)
                """);
            ps.execute("""
                INSERT INTO TSS_BCOMP_FULL_RECORD_NEW(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,ORIGIN_ROW_JSON,FIELDS_JSON,DETAIL_JSON)
                VALUES('legacy',1,'3','legacy','["A"]','[]','{}')
                """);
        }
    }

    @Test void storesAllOccurrencesAndFieldCombinationsWhileExcludingFailedAndSpeculativeAttempts() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url)) {
            schema(driver,url);
            String[] args=task(driver,"all");
            String run=UUID.randomUUID().toString();
            FullDifferenceStage.start(driver,run,args);
            // A crashed attempt committed a batch before Spark retried the partition.
            try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,0,1)) {
                writer.append(row("loser","3","f"),null,101);
            }
            assertEquals(100,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_STAGE_NEW WHERE ATTEMPT_ID=1"));
            var winner=new FullDifferenceStage.PartitionManifest(0,2);
            try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,0,2)) {
                for(int i=0;i<130;i++) {
                    String field="f"+i;
                    long occurrences=i==0?20001:1;
                    writer.append(row("A"+i,"4",field),new FieldPattern(List.of(field)),occurrences,new String[]{"A"},new String[]{"B"});
                    winner.totals.countDifference("4",List.of(field),occurrences);
                }
                writer.flush();
            }
            var other=new FullDifferenceStage.PartitionManifest(1,3);
            try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,1,3)) {
                writer.append(row("destination","2","v"),null,3,null,new String[]{"B"});
                other.totals.countDifference("2",List.of(),3);
                writer.append(row("origin","3","v"),null,2,new String[]{"A"},null);
                other.totals.countDifference("3",List.of(),2);
                writer.flush();
            }
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW"));
            DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(other,winner),2);
            assertEquals(20130,scalar(driver,"SELECT DIFFERENT_SAMPLES FROM TSS_BCOMP_RESULT_NEW"));
            assertEquals(1,scalar(driver,"SELECT FULL_ARCHIVE_VERSION FROM TSS_BCOMP_RESULT_NEW"));
            assertEquals(1,scalar(driver,"SELECT FULL_ARCHIVE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW"));
            assertEquals(1,scalar(driver,"SELECT RECORD_STORAGE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW"));
            assertEquals(20135,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW"));
            assertEquals(1,scalar(driver,"SELECT MIN(DIFF_NO) FROM TSS_BCOMP_FD_1"));
            assertEquals(20135,scalar(driver,"SELECT MAX(DIFF_NO) FROM TSS_BCOMP_FD_1"));
            assertEquals(20131,scalar(driver,"SELECT MIN(DIFF_NO) FROM TSS_BCOMP_FD_1 WHERE COMP_INDEX_STR='destination'"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1 WHERE COMP_INDEX_STR='loser'"));
            assertEquals(3,scalar(driver,"SELECT SAMPLE_COUNT FROM TSS_BCOMP_FIELD_DIFF_NEW WHERE PATTERN_ID='__OTHER__'"));
            assertEquals(130,scalar(driver,"SELECT COUNT(DISTINCT PATTERN_ID) FROM TSS_BCOMP_FD_1"));
            assertEquals(20001,scalar(driver,"SELECT DIFFERENT_COUNT FROM TSS_BCOMP_FIELD_COUNT_NEW WHERE FIELD_NAME='f0'"));
            FullDifferenceStage.remove(driver,run);
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_STAGE_NEW"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_WIN_NEW"));
            try(var c=DriverManager.getConnection(url);var late=new FullDifferenceStage.Writer(c,run,1,4)) {
                late.append(row("late","2","v"),null,1);
                assertThrows(SQLException.class,late::flush);
            }
            assertEquals(20135,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1"));
        }
    }

    @Test void publishesEmptyAndFullyMatchedRunsWithoutDetailRows() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url)) {
            schema(driver,url);
            for(long matched:new long[]{0,3_000_000_000L}) {
                String[] args=task(driver,"matched"+matched);
                String run=UUID.randomUUID().toString();
                FullDifferenceStage.start(driver,run,args);
                var winner=new FullDifferenceStage.PartitionManifest(0,1);
                winner.totals.matched=matched;
                DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1);
                assertEquals(matched,scalar(driver,"SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
                assertEquals(matched,scalar(driver,"SELECT MATCHED_COUNT FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='"+run+"'"));
                assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1"));
                assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW"));
                assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FIELD_DIFF_NEW"));
                FullDifferenceStage.remove(driver,run);
            }
        }
    }

    @Test void replacingTheDailyResultPreservesEachFullRunAfterStageCleanup() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url)) {
            schema(driver,url);
            legacyArchive(driver);
            for(String batch:List.of("first","second")) {
                String run=publishDifference(driver,url,batch);
                assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW WHERE RUN_ID='"+run+"'"));
            }
            try(var ps=driver.createStatement();var rows=ps.executeQuery("""
                SELECT a.TASK_BATCH,r.COMP_INDEX_STR,r.DIFF_NO,a.DIFFERENT_SAMPLES,a.DETAIL_LIMIT,a.LAST_FILTER_ID,a.RECORD_STORAGE_VERSION
                FROM TSS_BCOMP_FULL_ARCHIVE_NEW a JOIN TSS_BCOMP_FD_1 r ON a.RUN_ID=r.RUN_ID
                WHERE a.BCOMP_INDEX=1 AND a.RESULT_DATE='20261126' ORDER BY a.TASK_BATCH
                """)) {
                for(String batch:List.of("first","second")) {
                    assertTrue(rows.next());
                    assertEquals(batch,rows.getString(1));
                    assertEquals(batch,rows.getString(2));
                    assertEquals(1,rows.getLong(3));
                    assertEquals(1,rows.getLong(4));
                    assertEquals(-1,rows.getInt(5));
                    assertNull(rows.getString(6));
                    assertEquals(1,rows.getInt(7));
                }
                assertFalse(rows.next());
            }
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_RUN_NEW"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_RECORD_NEW"));
            assertEquals(0,scalar(driver,"SELECT RECORD_STORAGE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID='legacy'"));
        }
    }

    @Test void failedPublicationRollsBackDailyReplacementAndWinnerSelection() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url)) {
            schema(driver,url);
            publishDifference(driver,url,"earlier-full");
            var saved=new ResultAggregate(1);
            saved.difference("3","previous",()->row("previous","3","v"));
            DailyResultPublisher.publish(driver,task(driver,"old"),CONTEXT,saved);
            String[] args=task(driver,"new");
            String run=UUID.randomUUID().toString();
            FullDifferenceStage.start(driver,run,args);
            var winner=new FullDifferenceStage.PartitionManifest(0,2);
            winner.totals.countDifference("3",List.of(),1);
            // Publication must verify that all reported rows were actually committed.
            assertThrows(SQLException.class,()->DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1));
            try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,0,2)) {
                writer.append(row("rejected","3","v"),null,1,new String[]{"A"},null);writer.flush();
            }
            try(var ps=driver.createStatement()) {
                ps.execute("ALTER TABLE TSS_BCOMP_FD_1 ADD CONSTRAINT reject_write CHECK(COMP_INDEX_STR<>'rejected')");
            }
            assertThrows(SQLException.class,()->DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1));
            try(var ps=driver.createStatement()) {
                ps.execute("ALTER TABLE TSS_BCOMP_FD_1 DROP CONSTRAINT reject_write");
                ps.execute("ALTER TABLE TSS_BCOMP_TASK_NEW ADD CONSTRAINT reject_completion CHECK(TASK_BATCH<>'new' OR TASK_STATE<>'3')");
            }
            assertThrows(SQLException.class,()->DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW WHERE COMP_INDEX_STR='previous'"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW WHERE TASK_BATCH='old'"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE TASK_BATCH='new' AND TASK_STATE='2'"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE TASK_BATCH='earlier-full'"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE TASK_BATCH='new'"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1 WHERE COMP_INDEX_STR='earlier-full'"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FD_1 WHERE COMP_INDEX_STR='rejected'"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_WIN_NEW"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_STAGE_NEW"));
        }
    }

    @Test void missingDedicatedTableRollsBackPublication() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url);var reader=Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) {
            RunScript.execute(driver,reader);
            assertThrows(SQLException.class,()->publishDifference(driver,url,"missing-table"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW"));
            assertEquals(1,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE TASK_STATE='2'"));
        }
    }

    @Test void logsOnlyFullPublicationPhasesAndSeparatesCommitFromRolledBackWrites() throws Exception {
        var messages=new ArrayList<String>();
        var appender=new AbstractAppender("full-publication-phases",null,null,true,Property.EMPTY_ARRAY) {
            public void append(LogEvent event) {
                assertNull(event.getThrown());
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        var logger=(org.apache.logging.log4j.core.Logger)LogManager.getLogger(FullPublicationTrace.class);
        Level previous=logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var c=DriverManager.getConnection(url)) {
            schema(c,url);
            DailyResultPublisher.publish(c,task(c,"ordinary"),CONTEXT,new ResultAggregate(0));
            assertTrue(messages.isEmpty());
            String run=publishDifference(c,url,"secret-sample-value");
            for(String phase:List.of("LOCK_TASK","VERIFY_STAGE_COUNTS","COPY_TO_ARCHIVE","WRITE_FIELD_PATTERNS","COMMIT_PUBLICATION")) {
                assertTrue(messages.stream().anyMatch(message->message.startsWith("fullSample runId="+run+" phase="+phase+" state=DONE elapsedMs=")));
            }
            assertFalse(messages.stream().anyMatch(message->message.contains("secret-sample-value")));
            messages.clear();
            String[] args=task(c,"failed");
            String failed=UUID.randomUUID().toString();
            FullDifferenceStage.start(c,failed,args);
            var winner=new FullDifferenceStage.PartitionManifest(0,7);
            winner.totals.countDifference("3",List.of(),1);
            assertThrows(SQLException.class,()->DailyResultPublisher.publishFull(c,args,CONTEXT,failed,List.of(winner),1));
            assertTrue(messages.stream().allMatch(message->message.startsWith("fullSample runId="+failed+" ")));
            assertTrue(messages.stream().anyMatch(message->message.contains("partition=0 attempt=7")
                && message.contains("expected=[0, 1, 0, 0, 0] stored=[0, 0, 0, 0, 0]")));
            assertTrue(messages.stream().anyMatch(message->message.contains("phase=VERIFY_STAGE_COUNTS state=FAILED")));
            assertTrue(messages.stream().anyMatch(message->message.contains("phase=ROLLBACK_PUBLICATION state=DONE")));
            assertFalse(messages.stream().anyMatch(message->message.contains("phase=COMMIT_PUBLICATION")));
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    @Test void cancelledTaskCannotPublishAnArchiveFromItsStagedRows() throws Exception {
        String url="jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL";
        try(var driver=DriverManager.getConnection(url);var statement=driver.createStatement()) {
            schema(driver,url);
            String[] args=task(driver,"cancelled");
            String run=UUID.randomUUID().toString();
            FullDifferenceStage.start(driver,run,args);
            try(var c=DriverManager.getConnection(url);var writer=new FullDifferenceStage.Writer(c,run,0,1)) {
                writer.append(row("cancelled","3","v"),null,1,new String[]{"A"},null);
                writer.flush();
            }
            var winner=new FullDifferenceStage.PartitionManifest(0,1);
            winner.totals.countDifference("3",List.of(),1);
            statement.execute("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='5' WHERE TASK_BATCH='cancelled'");
            assertThrows(SQLException.class,()->DailyResultPublisher.publishFull(driver,args,CONTEXT,run,List.of(winner),1));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_FULL_ARCHIVE_NEW"));
            assertEquals(0,scalar(driver,"SELECT COUNT(*) FROM TSS_BCOMP_RESULT_NEW"));
        }
    }
}
