package cn.sunline.tss.compare.configuration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.sunline.tss.compare.storage.FullSampleStorageStatus;
import cn.sunline.tss.compare.storage.FullSampleTables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

class ArchiveStorageLoggingTest {
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final Logger statusLogger = (Logger) LoggerFactory.getLogger(FullSampleStorageStatus.class);
    private final Logger prepareLogger = (Logger) LoggerFactory.getLogger(ConfigurationFullSampleStorage.class);

    @BeforeEach void capture() {
        events.start();
        statusLogger.addAppender(events);
        prepareLogger.addAppender(events);
    }

    @AfterEach void release() {
        statusLogger.detachAppender(events);
        prepareLogger.detachAppender(events);
        events.stop();
    }

    @Test void distinguishesMissingTableFromMissingQueryIndexOnStatusReads() throws SQLException {
        try (var c = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID());
             var s = c.createStatement()) {
            s.execute("CREATE TABLE TSS_BCOMP_FULL_ARCHIVE_NEW(RUN_ID VARCHAR(36) PRIMARY KEY)");
            assertThat(FullSampleStorageStatus.inspect(c, 150, 1).ready()).isFalse();
            verifyLog("status", "result=UNREADY", "reason=TABLE_NOT_VISIBLE");
            FullSampleTables.ensure(c, 150);
            s.execute("DROP INDEX TSS_FD_150_K");
            assertThat(FullSampleStorageStatus.inspect(c, 150, 1).ready()).isFalse();
            verifyLog("status", "result=UNREADY", "reason=QUERY_INDEX");
        }
    }

    @Test void prepareLogsSafeNativeErrorWhenConnectionCannotBeAcquired() throws SQLException {
        DataSource source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException("example-secret jdbc:example:", "08001", 19));
        assertThat(new ConfigurationFullSampleStorage(source).prepare(150)).contains("尚未就绪");
        verifyLog("prepare", "result=ERROR", "sqlState=08001", "vendorCode=19",
            "ConfigurationFullSampleStorage.prepare");
    }

    @Test void statusLogsCauseAndPropagatesConnectionAcquisitionFailure() throws SQLException {
        DataSource source = mock(DataSource.class);
        var denied = new SQLException("example-secret jdbc:example:", "28000");
        when(source.getConnection()).thenThrow(denied);
        assertThatThrownBy(() -> new ConfigurationFullSampleStorage(source).status(150))
            .isInstanceOf(CannotGetJdbcConnectionException.class).hasRootCause(denied);
        verifyLog("status", "result=ERROR", "stage=READ_CONFIGURATION", "sqlState=28000", "SQLException");
    }

    @Test void prepareIncludesSuppressedCloseFailureAndKeepsCredentialsOutOfLogs() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(false);
        doThrow(new SQLTransientConnectionException("example-secret jdbc:example:")).when(connection).close();
        assertThat(new ConfigurationFullSampleStorage(source).prepare(150)).contains("尚未就绪");
        verifyLog("prepare", "result=ERROR", "FullSampleTables.ensure",
            "Suppressed: java.sql.SQLTransientConnectionException");
    }

    @Test void statusLogsStructuralReasonAndKeepsTheApiMessage() throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID());
             var s = c.createStatement()) {
            s.execute("CREATE TABLE TSS_BCOMP_FD_150(WRONG_COLUMN VARCHAR(10))");
            var status = FullSampleStorageStatus.inspect(c, 150, 1);
            assertThat(status.message()).isEqualTo("无法验证全量差异表，请检查元数据库权限及表结构");
            verifyLog("status", "result=ERROR", "sqlState=HY000", "storageCheck=COLUMN_SET",
                "FullSampleTables.structureReady");
        }
    }

    private void verifyLog(String operation, String... details) {
        assertThat(events.list).hasSize(1);
        var event = events.list.get(0);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage()).contains("archiveStorageCheck", "component=service",
            "operation=" + operation, "bcompIndex=150", "table=TSS_BCOMP_FD_150")
            .contains(details).doesNotContain("example-secret", "jdbc:");
        events.list.clear();
    }
}
