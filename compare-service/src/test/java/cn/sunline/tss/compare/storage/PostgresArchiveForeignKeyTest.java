package cn.sunline.tss.compare.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Run against a disposable PostgreSQL database with PG_FK_TEST_URL, PG_FK_TEST_USER and PG_FK_TEST_PASSWORD. */
@EnabledIfEnvironmentVariable(named = "PG_FK_TEST_URL", matches = ".+")
class PostgresArchiveForeignKeyTest {
    private final String schema = "fk_" + UUID.randomUUID().toString().replace("-", "");
    private final String other = schema + "_other";
    private final long id = Integer.toUnsignedLong(UUID.randomUUID().hashCode()) + 1;
    private final String child = FullSampleTables.tableName(id).toLowerCase(java.util.Locale.ROOT);
    private static final String ARCHIVE = "tss_bcomp_full_archive_new";
    private Connection connection;
    private Statement sql;

    @BeforeEach
    void prepareArchive() throws SQLException {
        connection = DriverManager.getConnection(System.getenv("PG_FK_TEST_URL"),
            System.getenv("PG_FK_TEST_USER"), System.getenv("PG_FK_TEST_PASSWORD"));
        sql = connection.createStatement();
        sql.execute("CREATE SCHEMA " + schema);
        sql.execute("CREATE SCHEMA " + other);
        sql.execute("SET search_path TO " + schema);
        sql.execute("CREATE TABLE " + ARCHIVE + "(run_id varchar(36) PRIMARY KEY)");
        FullSampleTables.ensure(connection, id);
    }

    @AfterEach
    void removeSchemas() throws SQLException {
        if (connection == null) return;
        try (Connection fixture = connection; Statement cleanup = fixture.createStatement()) {
            cleanup.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            cleanup.execute("DROP SCHEMA IF EXISTS " + other + " CASCADE");
        }
    }

    @Test
    void ignoresIdenticallyNamedForeignKeyInAnotherSchema() throws SQLException {
        sql.execute("CREATE TABLE " + other + "." + child + "(run_id varchar(36) REFERENCES " + ARCHIVE +
            "(run_id) ON DELETE CASCADE, diff_no bigint, PRIMARY KEY(run_id,diff_no))");
        assertTrue(FullSampleTables.ready(connection, id));
        FullSampleTables.ensure(connection, id);
    }

    @Test
    void acceptsActualReferencedParentLaterInSearchPath() throws SQLException {
        sql.execute("ALTER TABLE " + ARCHIVE + " SET SCHEMA " + other);
        sql.execute("SET search_path TO " + schema + "," + other);
        assertTrue(FullSampleTables.ready(connection, id));
    }

    @Test
    void rejectsForeignKeyWhenAnotherArchiveShadowsItsParent() throws SQLException {
        sql.execute("CREATE TABLE " + other + "." + ARCHIVE + "(run_id varchar(36) PRIMARY KEY)");
        sql.execute("SET search_path TO " + other + "," + schema);
        assertRejectedForeignKey();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "FOREIGN KEY(run_id) REFERENCES %s(run_id) ON DELETE RESTRICT",
        "FOREIGN KEY(run_id,pattern_id) REFERENCES %s(run_id,tag) ON DELETE CASCADE",
        "FOREIGN KEY(pattern_id) REFERENCES %s(run_id) ON DELETE CASCADE",
        "FOREIGN KEY(run_id) REFERENCES %s(tag) ON DELETE CASCADE"})
    void rejectsMissingOrIncorrectForeignKey(String constraint) throws SQLException {
        sql.execute("ALTER TABLE " + ARCHIVE + " ADD COLUMN tag varchar(64) UNIQUE");
        sql.execute("ALTER TABLE " + ARCHIVE + " ADD UNIQUE(run_id,tag)");
        sql.execute("ALTER TABLE " + child + " DROP CONSTRAINT " + child + "_run_id_fkey");
        if (!constraint.isEmpty()) {
            sql.execute("ALTER TABLE " + child + " ADD " + constraint.formatted(ARCHIVE));
        }
        assertRejectedForeignKey();
    }

    private void assertRejectedForeignKey() {
        var error = assertThrows(FullSampleTables.StructureMismatch.class,
            () -> FullSampleTables.ensure(connection, id));
        assertEquals("ARCHIVE_FOREIGN_KEY", error.check());
    }
}
