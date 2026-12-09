package cn.sunline.tss.compare.storage;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/** Renders throwable types and source locations without copying messages or driver-supplied SQL. */
final class ArchiveStorageStackTrace {
    private static final int MAX_CHARS = 32 * 1024;
    private static final int MAX_THROWABLES = 32;
    private static final int MAX_FRAMES = 256;
    private static final String TRUNCATED = "\n... [stack trace truncated]";
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9_.$-]+(?:/0x[0-9A-Fa-f]+)?");
    private static final Pattern SQL_STATE = Pattern.compile("[A-Z0-9]{5}");

    private final StringBuilder text = new StringBuilder();
    private final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean truncated;

    private ArchiveStorageStackTrace() { }

    static String format(Throwable failure) {
        var trace = new ArchiveStorageStackTrace();
        trace.write(failure, "", "");
        return trace.text.toString();
    }

    static String sqlCodes(SQLException sql) {
        String state = sql.getSQLState();
        return "sqlState=" + (state != null && SQL_STATE.matcher(state).matches() ? state : "-")
            + " vendorCode=" + sql.getErrorCode();
    }

    private void write(Throwable failure, String indent, String caption) {
        if (failure == null || truncated) return;
        String type = symbol(failure.getClass().getName());
        if (seen.contains(failure)) {
            line(indent + caption + "[already shown: " + type + "]");
            return;
        }
        if (seen.size() >= MAX_THROWABLES) {
            truncate();
            return;
        }
        seen.add(failure);
        line(indent + caption + type + (failure instanceof SQLException sql ? " " + sqlCodes(sql) : ""));
        StackTraceElement[] frames = failure.getStackTrace();
        int count = Math.min(frames.length, MAX_FRAMES);
        for (int i = 0; i < count && !truncated; i++) {
            line(indent + "\tat " + frame(frames[i]));
        }
        if (frames.length > count) line(indent + "\t... [" + (frames.length - count) + " frames truncated]");
        for (Throwable suppressed : failure.getSuppressed()) {
            if (truncated) return;
            write(suppressed, indent + "\t", "Suppressed: ");
        }
        write(failure.getCause(), indent, "Caused by: ");
        if (failure instanceof SQLException sql) {
            write(sql.getNextException(), indent, "Next SQLException: ");
        }
    }

    private static String frame(StackTraceElement frame) {
        String origin = "Unknown Source";
        if (frame.isNativeMethod()) {
            origin = "Native Method";
        } else if (frame.getFileName() != null) {
            origin = symbol(frame.getFileName());
            if (frame.getLineNumber() >= 0) origin += ":" + frame.getLineNumber();
        }
        String method = frame.getMethodName();
        if (!"<init>".equals(method) && !"<clinit>".equals(method)) method = symbol(method);
        return symbol(frame.getClassName()) + "." + method + "(" + origin + ")";
    }

    private static String symbol(String value) {
        return value != null && value.length() <= 512 && SYMBOL.matcher(value).matches() ? value : "?";
    }

    private void line(String value) {
        if (truncated) return;
        if (text.length() + value.length() + 1 > MAX_CHARS - TRUNCATED.length()) {
            truncate();
            return;
        }
        if (!text.isEmpty()) text.append('\n');
        text.append(value);
    }

    private void truncate() {
        text.append(TRUNCATED);
        truncated = true;
    }
}
