package cn.sunline.tss.compare.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
        String detail = assertRejectedForeignKey("WRONG_PARENT");
        assertTrue(detail.contains("expectedParent=" + other + "." + ARCHIVE));
        assertTrue(detail.contains("actualParent=" + schema + "." + ARCHIVE));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"'' | NO_FOREIGN_KEY",
        "FOREIGN KEY(run_id) REFERENCES %s(run_id) ON DELETE RESTRICT | DELETE_RULE",
        "FOREIGN KEY(run_id,pattern_id) REFERENCES %s(run_id,tag) ON DELETE CASCADE | COMPOSITE",
        "FOREIGN KEY(pattern_id) REFERENCES %s(run_id) ON DELETE CASCADE | WRONG_CHILD_COLUMN",
        "FOREIGN KEY(run_id) REFERENCES %s(tag) ON DELETE CASCADE | WRONG_PARENT_COLUMN"})
    void rejectsMissingOrIncorrectForeignKey(String constraint, String reason) throws SQLException {
        sql.execute("ALTER TABLE " + ARCHIVE + " ADD COLUMN tag varchar(64) UNIQUE");
        sql.execute("ALTER TABLE " + ARCHIVE + " ADD UNIQUE(run_id,tag)");
        sql.execute("ALTER TABLE " + child + " DROP CONSTRAINT " + child + "_run_id_fkey");
        if (!constraint.isEmpty()) {
            sql.execute("ALTER TABLE " + child + " ADD " + constraint.formatted(ARCHIVE));
        }
        String detail = assertRejectedForeignKey(reason);
        assertTrue(detail.contains("fkCount=" + (constraint.isEmpty() ? 0 : 1)));
        assertTrue(detail.contains("expectedParent=" + schema + "." + ARCHIVE));
    }

    @Test
    void acceptsOneValidForeignKeyAmongUnrelatedCandidates() throws SQLException {
        sql.execute("ALTER TABLE " + child + " DROP CONSTRAINT " + child + "_run_id_fkey");
        sql.execute("ALTER TABLE " + child + " ADD FOREIGN KEY(pattern_id) REFERENCES " + ARCHIVE + "(run_id)");
        sql.execute("ALTER TABLE " + child + " ADD FOREIGN KEY(run_id) REFERENCES " + ARCHIVE + "(run_id) ON DELETE CASCADE");
        assertTrue(FullSampleTables.ready(connection, id));
    }

    @Test
    void validatesUsingOnlyTheOriginalConstraintColumnGrants() throws SQLException {
        try (var rows = sql.executeQuery("SHOW is_superuser")) {
            rows.next();
            org.junit.jupiter.api.Assumptions.assumeTrue("on".equals(rows.getString(1)),
                "catalog privilege fixture requires a disposable superuser connection");
        }
        String reader = schema + "_reader";
        connection.setAutoCommit(false);
        try {
            // All catalog ACL and role changes are private to this transaction and are rolled back.
            sql.execute("CREATE ROLE " + reader);
            sql.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + reader);
            sql.execute("GRANT SELECT ON " + child + ", " + ARCHIVE + " TO " + reader);
            sql.execute("REVOKE SELECT ON pg_catalog.pg_constraint FROM PUBLIC");
            sql.execute("GRANT SELECT (conrelid, confrelid, contype, confdeltype, conkey, confkey) "
                + "ON pg_catalog.pg_constraint TO " + reader);
            sql.execute("SET LOCAL ROLE " + reader);
            assertTrue(FullSampleTables.ready(connection, id));

            sql.execute("RESET ROLE");
            sql.execute("REVOKE SELECT (conkey) ON pg_catalog.pg_constraint FROM " + reader);
            sql.execute("SET LOCAL ROLE " + reader);
            var denied = assertThrows(SQLException.class, () -> FullSampleTables.ready(connection, id));
            assertEquals("42501", denied.getSQLState());
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
        }
    }

    @Test
    void omitsUnsafeIdentifiersFromFailureDetail() throws SQLException {
        String unexpectedParent = "\"bad=secret\nFORGED_LOG\"";
        sql.execute("CREATE TABLE " + unexpectedParent + "(run_id varchar(36) PRIMARY KEY)");
        sql.execute("ALTER TABLE " + child + " DROP CONSTRAINT " + child + "_run_id_fkey");
        sql.execute("ALTER TABLE " + child + " ADD FOREIGN KEY(run_id) REFERENCES " + unexpectedParent + "(run_id) ON DELETE CASCADE");
        String detail = assertRejectedForeignKey("WRONG_PARENT");
        assertFalse(detail.contains("secret"));
        assertFalse(detail.contains("\n"));
    }

    private String assertRejectedForeignKey(String reason) {
        var error = assertThrows(FullSampleTables.StructureMismatch.class,
            () -> FullSampleTables.ensure(connection, id));
        assertEquals("ARCHIVE_FOREIGN_KEY", error.check());
        assertEquals("HY000", error.getSQLState());
        assertTrue(error.detail().contains("reason=" + reason), error::detail);
        assertTrue(error.detail().contains("child=" + schema + "." + child));
        return error.detail();
    }
}
