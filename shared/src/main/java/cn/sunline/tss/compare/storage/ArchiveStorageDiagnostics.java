package cn.sunline.tss.compare.storage;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.regex.Pattern;

/** Operator log fields for archive readiness. Never include SQL, connection URLs or exception messages. */
public final class ArchiveStorageDiagnostics {
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}\\p{N}_.$-]{1,128}");
    private static final Pattern DRIVER = Pattern.compile("[A-Za-z0-9 ()._+/-]{1,128}");

    private ArchiveStorageDiagnostics() {}

    public static String connectionInfo(Connection connection) {
        if (connection == null) return "connection=unavailable";
        try {
            // Some drivers query the server for metadata. An optional probe must not abort a caller's transaction.
            if (!connection.getAutoCommit()) return "connection=transactional";
            DatabaseMetaData md = connection.getMetaData();
            return "driver=" + field(md::getDriverName, DRIVER) + " driverVersion=" + field(md::getDriverVersion, DRIVER)
                + " catalog=" + field(connection::getCatalog, IDENTIFIER) + " schema=" + field(connection::getSchema, IDENTIFIER)
                + " login=" + field(md::getUserName, IDENTIFIER);
        } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
            return "connection=unavailable";
        }
    }

    /** One multiline log event; UI status and persisted task reasons continue using their short summaries. */
    public static String failure(Connection connection, Throwable failure) {
        StringBuilder text = new StringBuilder();
        if (connection != null) text.append(connectionInfo(connection)).append(' ');
        SQLException sql = null;
        FullSampleTables.StructureMismatch mismatch = null;
        Throwable cause = failure;
        for (int i = 0; cause != null && i < 16; i++, cause = cause.getCause()) {
            if (sql == null && cause instanceof SQLException e) sql = e;
            if (cause instanceof FullSampleTables.StructureMismatch e) {
                mismatch = e;
                break;
            }
        }
        text.append(sql == null ? "sqlState=-" : ArchiveStorageStackTrace.sqlCodes(sql));
        if (mismatch != null) {
            text.append(" storageCheck=").append(mismatch.check());
            if (!mismatch.detail().isEmpty()) text.append(' ').append(mismatch.detail());
        }
        return text.append('\n').append(ArchiveStorageStackTrace.format(failure)).toString();
    }

    @FunctionalInterface
    private interface MetadataField { String read() throws SQLException; }

    private static String field(MetadataField field, Pattern allowed) {
        try {
            String value = field.read();
            if (value == null || value.isEmpty()) return "-";
            return value.length() <= 128 && allowed.matcher(value).matches() ? value : "<redacted>";
        } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
            return "-";
        }
    }
}
