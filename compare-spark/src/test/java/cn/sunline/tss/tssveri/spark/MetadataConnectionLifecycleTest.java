package cn.sunline.tss.tssveri.spark;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.EOFException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static cn.sunline.tss.tssveri.spark.MetadataLifecycleDriver.*;
import cn.sunline.tss.tssveri.spark.MetadataLifecycleDriver.Scenario;

/** Real local Spark/H2 work; only JDBC transport/lifecycle faults are injected. */
class MetadataConnectionLifecycleTest {
    private final Map<String,String> previousProperties=new HashMap<>();
    private final MetadataLifecycleDriver driver=new MetadataLifecycleDriver();
    private final Scenario scenario=new Scenario();
    private final List<LogEvent> events=new CopyOnWriteArrayList<>();
    private final AbstractAppender appender=new AbstractAppender("metadata-phases",null,null,true,Property.EMPTY_ARRAY) {
        @Override public void append(LogEvent event) { events.add(event.toImmutable()); }
    };
    private org.apache.logging.log4j.core.Logger logger;
    private Level previousLevel;
    private String url;

    @BeforeEach void setup() throws Exception {
        Map.of("spark.master","local[2]","spark.ui.enabled","false",
            "spark.driver.host","127.0.0.1","spark.driver.bindAddress","127.0.0.1",
            "spark.default.parallelism","2","spark.sql.shuffle.partitions","2")
            .forEach((key,value)->{previousProperties.put(key,System.getProperty(key));System.setProperty(key,value);});
        DriverManager.registerDriver(driver);
        org.apache.spark.sql.execution.datasources.jdbc.DriverRegistry.register(MetadataLifecycleDriver.class.getName());
        url="jdbc:h2:mem:metadata_phases_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
        SCENARIOS.put(url,scenario);
        try(var connection=DriverManager.getConnection(url,"sa","");var statement=connection.createStatement()) {
            try(var schema=Files.newBufferedReader(Path.of("../sql/create_bcomp_new.sql"))) {
                org.h2.tools.RunScript.execute(connection,schema);
            }
            statement.execute("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_SAMPLE_LIMIT) VALUES(1,'connection lifecycle',0)");
            statement.execute("INSERT INTO TSS_BCOMP_DATABASE_CONFIG_NEW(DATABASE_ID,DATABASE_NAME) VALUES(1,'origin'),(2,'destination')");
            statement.execute("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID) VALUES(1,1,2)");
            statement.execute("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_IGNORE_FLAG) VALUES(1,'ID','1',1,1,'1','0'),(1,'VAL','1',2,2,'0','0')");
            statement.execute("INSERT INTO TSS_BCOMP_TASK_NEW(BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,BCOMP_TIME_NODE,TASK_STATE) VALUES(1,'20261123','phase-batch','D','2')");
            statement.execute("CREATE TABLE PHASE_OLD(ID VARCHAR(20),VAL VARCHAR(20))");
            statement.execute("CREATE TABLE PHASE_NEW(ID VARCHAR(20),VAL VARCHAR(20))");
            statement.execute("INSERT INTO PHASE_OLD VALUES('1','same')");
            statement.execute("INSERT INTO PHASE_NEW VALUES('1','same')");
        }
        logger=(org.apache.logging.log4j.core.Logger)LogManager.getLogger(SparkHandlerTable.class);
        previousLevel=logger.getLevel();logger.setLevel(Level.INFO);appender.start();logger.addAppender(appender);
    }

    @AfterEach void cleanup() throws Exception {
        if(SparkSession.getDefaultSession().isDefined()) SparkSession.getDefaultSession().get().stop();
        SparkSession.clearActiveSession();SparkSession.clearDefaultSession();
        logger.removeAppender(appender);appender.stop();logger.setLevel(previousLevel);
        SCENARIOS.remove(url);DriverManager.deregisterDriver(driver);
        previousProperties.forEach((key,value)->{if(value==null)System.clearProperty(key);else System.setProperty(key,value);});
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void publishesOnFreshConnectionAfterClosingMetadataScopesBeforeLongWork(int sampleLimit) throws Exception {
        // The startup connection deterministically gets EOF if publication reuses it.
        setBatchSize("ignored-invalid-setting");
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=" + sampleLimit);
        execute("INSERT INTO PHASE_OLD VALUES('2','first'),('3','second')");
        SparkHandlerTable.main(arguments());

        assertEquals("3",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        assertEquals("1",value("SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        assertEquals("2", value("SELECT ONLY_ORIGIN_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        assertEquals(Integer.toString(sampleLimit), value("SELECT COUNT(*) FROM TSS_BCOMP_DTL_NEW"));
        verifyReadsAndPublication();
        String summary=timing("DONE","init","metadata","fields","resolveFields","countA","countB",
            "planRead","writeReadMode","buildRdd","patternPass","samplePass","publish","close",
            "readAStage","readBStage","shuffleStageMax","groupStageMax","writeSamples","commitPublication");
        assertTrue(summary.contains(" readPartitions=1 "));
        assertFalse(summary.contains("stageFullMs="));
        assertTrue(scenario.violations.isEmpty(),scenario.violations.toString());
        assertEquals(1,scenario.connections.stream().filter(c->"STARTUP".equals(c.role)).count());
        assertEquals(1,scenario.connections.stream().filter(c->"STRATEGY".equals(c.role)).count());
        assertEquals(1,scenario.connections.stream().filter(c->"PUBLISH".equals(c.role)&&c.openedAfterComparison).count(),
            "The publication connection must be created after distributed reads");
        assertTrue(scenario.connections.stream().allMatch(c->c.closed),"Every metadata connection must close");
        assertTrue(events.stream().anyMatch(e->e.getMessage().getFormattedMessage().contains("phase=COMPLETE")));
        assertTrue(fullSampleMessages().isEmpty());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"500"})
    void fullRunUsesPublishedArchiveIdFromStoragePreparationThroughCompletion(String batchSize) throws Exception {
        if (batchSize != null) setBatchSize(batchSize);
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=-1");
        execute("INSERT INTO PHASE_OLD VALUES('2','sample-secret')");
        SparkHandlerTable.main(arguments());

        String run = value("SELECT RUN_ID FROM TSS_BCOMP_FULL_ARCHIVE_NEW");
        verifyReadsAndPublication();
        String summary=timing("DONE","prepareStorage","countA","countB","stageFull","publish","cleanup","close",
            "readAStage","readBStage","shuffleStageMax","groupStageMax","writerJdbcMax","writerExecute","writerCommit",
            "copyToArchive","writeFieldPatterns","commitPublication");
        assertTrue(summary.contains(" runId="+run+" "));
        assertFalse(summary.contains("patternPassMs="));
        assertEquals(run, UUID.fromString(run).toString());
        assertEquals("1", value("SELECT COUNT(*) FROM TSS_BCOMP_FD_1"));
        var messages = fullSampleMessages();
        assertTrue(messages.stream().allMatch(m -> m.contains("fullSample runId=" + run + " ")));
        assertTrue(messages.get(0).contains("bcompIndex=1 "));
        assertTrue(messages.get(0).contains("table=TSS_BCOMP_FD_1"));
        assertTrue(messages.stream().anyMatch(m -> m.contains("archiveStorageCheck component=spark")
                && m.contains("result=READY") && m.contains("driver=H2 JDBC Driver")));
        String expectedBatchSize = batchSize == null ? "100" : batchSize;
        assertTrue(messages.stream().anyMatch(m -> m.contains("phase=STAGE_FULL state=START") && m.endsWith("batchSize=" + expectedBatchSize)));
        assertTrue(messages.stream().anyMatch(m -> m.contains("phase=STAGE_WINNER state=DONE") && m.contains("onlyOrigin=1 ")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("phase=CLEANUP_STAGE state=DONE")));
        assertTrue(messages.get(messages.size()-1).contains("phase=COMPLETE state=DONE"));
        assertTrue(messages.stream().noneMatch(m -> m.contains("sample-secret") || m.contains("jdbc:")));
    }

    @Test void invalidFullSampleBatchSizeFailsBeforeWorkAndReportsControlledReason() throws Exception {
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=-1");
        setBatchSize("sensitive-invalid-value");
        assertThrows(IllegalArgumentException.class, () -> SparkHandlerTable.main(arguments()));

        assertEquals(0, scenario.sourceCounts.get());
        assertEquals("4", value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        String reason = value("SELECT FTASK_REASON FROM TSS_BCOMP_TASK_NEW");
        assertTrue(reason.contains("spark.compare.fullSampleBatchSize"));
        assertTrue(reason.contains("10000"));
        assertFalse(reason.contains("sensitive-invalid-value"));
        String summary=timing("FAILED","init","metadata","close");
        assertFalse(summary.contains("countAMs=") || summary.contains("sensitive-invalid-value"));
    }

    private void verifyReadsAndPublication() {
        assertEquals(2,scenario.sourceCounts.get(),"One COUNT per side");
        assertEquals(2,scenario.distributedReads.get(),"One existing source partition per side");
        assertEquals(1,scenario.publications.get(),"No second publication");
    }

    @Test void failedDestinationCountDoesNotInventReadTimings() throws Exception {
        scenario.destinationCountFailure=new SQLException(SECRET,"08006");
        var failure=assertThrows(SQLException.class,()->SparkHandlerTable.main(arguments()));
        assertSame(scenario.destinationCountFailure,failure.getCause());
        assertEquals(2,scenario.sourceCounts.get());
        assertEquals(0,scenario.distributedReads.get());
        assertEquals(0,scenario.publications.get());
        String line=timing("FAILED","countA","countB","failureReport","close");
        assertTrue(line.contains("failedAt=countB ") && Arrays.asList(line.split(" ")).contains("rowsA=1"),line);
        assertFalse(line.contains("rowsB=") || line.contains("readAStageMs=") || line.contains("publishMs="),line);
    }

    @Test void fullCleanupKeepsOriginalFailurePhase() throws Exception {
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=-1");
        scenario.publicationFailure=new SQLException(SECRET,"08006");
        assertSame(scenario.publicationFailure,assertThrows(SQLException.class,()->SparkHandlerTable.main(arguments())));
        verifyReadsAndPublication();
        String line=timing("FAILED","stageFull","publish","rollbackPublication","cleanup","failureReport","close");
        assertTrue(line.contains("failedAt=publish "),line);
        assertEquals("4",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
    }

    private List<String> summaries() {
        return events.stream().map(e -> e.getMessage().getFormattedMessage())
            .filter(m->m.startsWith("compareTiming ")).toList();
    }

    private String timing(String state,String... phases) {
        var lines=summaries();
        assertEquals(1,lines.size(),"One timing summary per application");
        String line=lines.get(0);
        assertTrue(line.contains("state="+state+" ") && line.contains(" bcompIndex=1 ")
            && line.contains(" batch=phase-batch ") && line.contains(" applicationId=local-"),line);
        assertFalse(line.contains(SECRET) || line.contains("sample-secret") || line.contains("jdbc:")
            || line.contains("SELECT") || line.contains("PHASE_"),line);
        var values=new HashMap<String,Long>();
        for(String field:line.split(" ")) {
            if(field.contains("Ms=")) {
                var parts=field.split("=");
                assertNull(values.put(parts[0],Long.parseLong(parts[1])),field);
            }
        }
        assertTrue(values.get("totalMs")>0,line);
        for(var phase:phases) assertTrue(values.getOrDefault(phase+"Ms",-1L)>=0,line);
        return line;
    }

    @ParameterizedTest @ValueSource(ints={1,-1})
    void canDisableTimingWithoutChangingReadsOrPublication(int sampleLimit) throws Exception {
        String key="spark.compare.timing.enabled";
        previousProperties.put(key,System.setProperty(key,"false"));
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT="+sampleLimit);
        execute("INSERT INTO PHASE_OLD VALUES('2','only')");
        SparkHandlerTable.main(arguments());
        verifyReadsAndPublication();
        assertEquals("1",value("SELECT ONLY_ORIGIN_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        assertTrue(summaries().isEmpty());
    }

    private void setBatchSize(String value) {
        String key = "spark.compare.fullSampleBatchSize";
        previousProperties.put(key, System.setProperty(key, value));
    }

    @Test void invalidFullSampleTableReportsSameRunAndSafeStructureCheckInTaskAndLog() throws Exception {
        execute("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=-1");
        execute("CREATE TABLE TSS_BCOMP_FD_1(PRIVATE_UNEXPECTED_COLUMN INT)");
        assertThrows(SQLException.class, () -> SparkHandlerTable.main(arguments()));

        assertEquals("4", value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        String reason = value("SELECT FTASK_REASON FROM TSS_BCOMP_TASK_NEW");
        String run = UUID.fromString(reason.split(" ")[1].substring("runId=".length())).toString();
        assertTrue(reason.startsWith("fullSample runId=" + run + " phase=PREPARE_FULL_STORAGE "));
        assertTrue(reason.contains("[SQLSTATE=HY000] [storageCheck=COLUMN_SET]"));
        assertFalse(reason.contains("\nat "));
        var messages = fullSampleMessages();
        assertTrue(messages.stream().allMatch(m -> m.contains("runId=" + run + " ")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("phase=PREPARE_FULL_STORAGE state=FAILED") && m.contains("storageCheck=COLUMN_SET")));
        var diagnostic = messages.stream().filter(m -> m.contains("archiveStorageCheck component=spark")
                && m.contains("result=ERROR")).findFirst().orElseThrow();
        assertTrue(diagnostic.contains("bcompIndex=1 "));
        assertTrue(diagnostic.contains("applicationId=") && diagnostic.contains("driver=H2 JDBC Driver"));
        assertTrue(diagnostic.contains("sqlState=HY000") && diagnostic.contains("storageCheck=COLUMN_SET"));
        assertTrue(diagnostic.contains("at cn.sunline.tss.compare.storage.FullSampleTables.structureReady("));
        assertTrue(messages.stream().noneMatch(m -> m.contains("PRIVATE_UNEXPECTED_COLUMN") || m.contains("jdbc:")));
        assertTrue(events.stream().filter(e -> e.getMessage().getFormattedMessage().contains("fullSample runId="))
                .allMatch(e -> e.getThrown() == null));
    }

    private List<String> fullSampleMessages() {
        return events.stream().map(e -> e.getMessage().getFormattedMessage())
                .filter(m -> m.contains("fullSample runId=")).toList();
    }

    @Test void freezesMappingBeforeMetadataEditsAndKeepsComparisonUsableWithInvalidSideMapping() throws Exception {
        execute("""
            UPDATE TSS_BCOMP_TABLE_SQL_NEW SET RECORD_QUERY_CONFIG='{"origin":{"table":"PHASE_OLD","keys":{"ID":"ID"}},"destination":false}'
            """);
        scenario.editBeforePublication="""
            UPDATE TSS_BCOMP_TABLE_SQL_NEW SET ORIG_SQL='WRONG_TABLE',RECORD_QUERY_CONFIG='{"origin":{"table":"WRONG_TABLE","keys":{"ID":"WRONG_ID"}}}'
            """;

        SparkHandlerTable.main(arguments());

        assertEquals("3",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        assertEquals("WRONG_TABLE",value("SELECT ORIG_SQL FROM TSS_BCOMP_TABLE_SQL_NEW"));
        String persisted=value("SELECT QUERY_CONTEXT_JSON FROM TSS_BCOMP_RESULT_NEW");
        assertNotNull(persisted,"Publication must persist an immutable context captured before the edit");
        var mapper=new ObjectMapper();
        var context=mapper.readTree(persisted);
        assertEquals("(SELECT ID,VAL FROM PHASE_OLD) old_src",context.path("origin").path("source").asText());
        assertEquals(mapper.readTree("{\"table\":\"PHASE_OLD\",\"keys\":{\"ID\":\"ID\"}}"),context.path("origin").path("lookup"));
        assertEquals(mapper.readTree("{\"table\":\"\",\"keys\":{}}"),context.path("destination").path("lookup"));
    }

    @Test void doesNotReplayFailedPublicationAndRollsBackToPreviousResult() throws Exception {
        publishPreviousResult();
        var failure=new SQLException(SECRET,"08006",new EOFException(SECRET));
        scenario.publicationFailure=failure;

        assertSame(failure,assertThrows(SQLException.class,()->SparkHandlerTable.main(arguments())));

        String summary=timing("FAILED","publish","close");
        assertTrue(summary.contains("failedAt=publish "),summary);
        assertEquals(1,scenario.publications.get(),"Publication must not be replayed");
        assertEquals("99",value("SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        assertEquals("4",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        assertEquals("SQLException [SQLSTATE=08006] -> EOFException",value("SELECT FTASK_REASON FROM TSS_BCOMP_TASK_NEW"));
        assertEquals(Boolean.TRUE,scenario.failureWrittenBeforeSparkClose);
        var event=events.stream().filter(e->e.getMessage().getFormattedMessage().contains("库表核对失败")).findFirst().orElseThrow();
        assertTrue(event.getMessage().getFormattedMessage().contains("phase=PUBLISH"));
        assertFalse(event.getMessage().getFormattedMessage().contains(SECRET));assertNull(event.getThrown());
        assertTrue(scenario.connections.stream().allMatch(c->c.closed));
    }

    @Test void uncertainCommitIsNotReplayedAndCannotOverwriteCommittedSuccess() throws Exception {
        publishPreviousResult();
        var failure=new SQLException(SECRET,"08007");scenario.commitFailure=failure;

        assertSame(failure,assertThrows(SQLException.class,()->SparkHandlerTable.main(arguments())));

        assertEquals(1,scenario.publications.get());
        assertEquals("3",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        assertNull(value("SELECT FTASK_REASON FROM TSS_BCOMP_TASK_NEW"));
        assertEquals("1",value("SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
    }

    @Test void publicationFailureDoesNotOverwriteAlreadySuccessfulOrCancelledTasks() throws Exception {
        publishPreviousResult();
        for(String state:List.of("3","5")) {
            execute("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2',FTASK_REASON=NULL");
            scenario.stateBeforePublication=state;

            assertThrows(SQLException.class,()->SparkHandlerTable.main(arguments()));

            assertEquals(state,value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
            assertNull(value("SELECT FTASK_REASON FROM TSS_BCOMP_TASK_NEW"));
            assertEquals("99",value("SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        }
        assertEquals(2,scenario.publications.get(),"One attempt for each independent job");
    }

    @Test void readModeFailureRemainsBestEffortWithSafePhaseDiagnostic() throws Exception {
        scenario.strategyFailure=new SQLException(SECRET,"08006");

        assertBestEffortStrategyFailure();
    }

    @Test void readModeConnectionOpenFailureDoesNotPreventFreshPublication() throws Exception {
        scenario.strategyOpenFailure=new SQLException(SECRET,"08006");

        assertBestEffortStrategyFailure();
    }

    @Test void readModeConnectionCloseFailureDoesNotPreventFreshPublication() throws Exception {
        scenario.strategyCloseFailure=new SQLException(SECRET,"08006");

        assertBestEffortStrategyFailure();
    }

    private void assertBestEffortStrategyFailure() throws Exception {

        SparkHandlerTable.main(arguments());

        assertEquals("3",value("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW"));
        assertEquals("1",value("SELECT MATCHED_COUNT FROM TSS_BCOMP_RESULT_NEW"));
        var warning=events.stream().filter(e->e.getLevel()==Level.WARN&&e.getMessage().getFormattedMessage().contains("BCOMP_READ_MODE失败")).findFirst().orElseThrow();
        assertTrue(warning.getMessage().getFormattedMessage().contains("phase=WRITE_READ_MODE"));
        assertTrue(warning.getMessage().getFormattedMessage().contains("SQLSTATE=08006"));
        assertFalse(warning.getMessage().getFormattedMessage().contains(SECRET));assertNull(warning.getThrown());
        assertTrue(scenario.violations.isEmpty(),scenario.violations.toString());
    }

    private void publishPreviousResult() throws Exception {
        try(var connection=DriverManager.getConnection(url,"sa","")) {
            var result=new ResultAggregate(0);result.matched=99;
            DailyResultPublisher.publish(connection,arguments(),DailyResultPublisher.context(connection,1),result);
        }
        execute("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2'");
    }
    private void execute(String sql) throws Exception {
        try(var connection=DriverManager.getConnection(url,"sa","");var statement=connection.createStatement()){statement.execute(sql);}
    }
    private String value(String sql) throws Exception {
        try(var connection=DriverManager.getConnection(url,"sa","");var statement=connection.createStatement();var result=statement.executeQuery(sql)) {
            assertTrue(result.next());return result.getString(1);
        }
    }
    private String[] arguments() {
        String metadata="jdbc:phase-test:metadata:"+url,business="jdbc:phase-test:business:"+url;
        return new String[]{"metadata-phases",metadata,"sa","",MetadataLifecycleDriver.class.getName(),"1000","1","20261123","phase-batch","D",
            business,"sa","",MetadataLifecycleDriver.class.getName(),"(SELECT ID,VAL FROM PHASE_OLD) old_src",
            business,"sa","",MetadataLifecycleDriver.class.getName(),"(SELECT ID,VAL FROM PHASE_NEW) new_src","20261123"};
    }

}
