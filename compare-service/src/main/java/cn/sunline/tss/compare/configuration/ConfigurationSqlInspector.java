package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.BusinessJdbc;
import cn.sunline.tss.compare.database.JdbcCurrentSchemaPolicy;
import cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.KeyOption;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

/** One validation request. Reuse only its two most recent connections and roll back after each query. */
final class ConfigurationSqlInspector implements AutoCloseable {
    private static final Pattern MISSING_COLUMN = Pattern.compile(
        "(?i)^(?:ERROR:\\s*)?(?:unknown\\s+)?column\\s+[\"']?([a-z_][a-z0-9_$.]{0,127})[\"']?\\s+(?:not found|does not exist|in\\b)");
    private final Map<Database,Connection> connections = new LinkedHashMap<>(2,0.75f,true);
    private final Set<Database> unreachable = new HashSet<>();
    private final boolean sharedReport;
    static final int TIMEOUT_SECONDS = 10;

    ConfigurationSqlInspector() { this(false); }
    private ConfigurationSqlInspector(boolean sharedReport) { this.sharedReport = sharedReport; }
    static ConfigurationSqlInspector forExport() { return new ConfigurationSqlInspector(true); }

    record Column(String label, int position) {}
    record Side(String resolvedTable, boolean caseSensitive, Map<String,Column> columns,
                List<KeyOption> keys) {
        boolean sameMainTable(Side other) {
            return resolvedTable.equals(other.resolvedTable)
                || (!caseSensitive && !other.caseSensitive && resolvedTable.equalsIgnoreCase(other.resolvedTable));
        }
    }

    static Side inspect(Database database, ConfigurationQuery query, boolean readKeys) {
        try (var inspector=new ConfigurationSqlInspector()) {
            return inspector.check(database,query,readKeys);
        }
    }

    Side check(Database database, ConfigurationQuery query, boolean readKeys) {
        JdbcCurrentSchemaPolicy.requireValid(database.url(),database.driver());
        if (unreachable.contains(database)) throw unavailable(query);
        try {
            var connection = connection(database);
            var metadata = connection.getMetaData();
            String product = metadata.getDatabaseProductName().toLowerCase(Locale.ROOT);
            boolean oracle = product.contains("oracle");
            boolean mysql = product.contains("mysql") || product.contains("mariadb") || product.contains("gdb")
                || product.contains("gbase") || product.contains("oceanbase");
            try {
                connection.setNetworkTimeout(Runnable::run, TIMEOUT_SECONDS*1000);
            } catch (SQLFeatureNotSupportedException | AbstractMethodError ignored) {
                // The connection properties and statement timeout also bound these drivers.
            }
            // Oracle EXPLAIN PLAN writes temporary rows to PLAN_TABLE. Never commit those rows.
            if (!oracle) connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try {
                explain(connection, query, oracle);
                var main = columns(connection, "SELECT * FROM "+query.table().getFullyQualifiedName(), query);
                var identifier = ConfigurationQuery.identifiers(metadata);
                checkLocalColumns(connection, query, identifier, mysql, main);
                var projections = query.projections(main.values().stream().map(Column::label).toList(),identifier);
                var output = columns(connection,query.statement(),query);
                if (!projections.equals(output.keySet())) {
                    throw ApiException.badRequest("INVALID_CONFIGURATION_SQL",query.side()+" SQL 返回字段与解析结果不一致，请明确指定查询字段");
                }
                List<KeyOption> keys = readKeys ? ConfigurationTableKeys.read(connection,query,product,mysql,identifier) : List.of();
                // An explicitly quoted identifier can name a different table from its unquoted spelling.
                String resolved = identifier.apply(query.table().getName());
                boolean exact = metadata.supportsMixedCaseIdentifiers()
                    || !resolved.equals(identifier.apply(query.mainTableName()));
                return new Side(resolved, exact, output, keys);
            } finally {
                connection.rollback();
            }
        } catch (ApiException error) {
            throw error;
        } catch (Exception | LinkageError failure) {
            release(database);
            throw unavailable(query);
        }
    }

    // EXPLAIN may bind a missing unqualified field to an outer row. Only probe unresolved filter
    // columns, using the already validated physical table names and the same connection/schema.
    private static void checkLocalColumns(Connection connection, ConfigurationQuery query,
                                          UnaryOperator<String> identifier, boolean mysql, Map<String,Column> main)
            throws SQLException {
        if (query.localColumns().isEmpty()) return;
        var cache = new LinkedHashMap<String,Map<String,Column>>();
        cache.put(query.table().getFullyQualifiedName(),main);
        for (var local : query.localColumns()) {
            String name=identifier.apply(local.column());
            boolean found=false;
            for (String table : local.tables()) {
                if (!cache.containsKey(table)) cache.put(table,columns(connection,"SELECT * FROM "+table,query));
                var column=cache.get(table).get(canonical(name));
                if (column!=null && (mysql || column.label().equals(name))) {
                    found=true;
                    break;
                }
            }
            if (!found) throw ApiException.badRequest("SQL_FIELD_NOT_FOUND",query.side()+" SQL "+local.description()
                +"的内层表中不存在字段 "+name+"，请核对字段或用表别名限定");
        }
    }

    private Connection connection(Database database) throws Exception {
        var existing=connections.get(database);
        if (existing!=null) return existing;
        if (connections.size()>=2) release(connections.keySet().iterator().next());
        try {
            var opened=BusinessJdbc.open(database);
            connections.put(database,opened);
            return opened;
        } catch (Exception | LinkageError error) {
            // A common unavailable endpoint must not cost one connection timeout per table.
            unreachable.add(database);
            throw error;
        }
    }

    private static ApiException unavailable(ConfigurationQuery query) {
        return ApiException.badRequest("SQL_DATABASE_UNAVAILABLE",query.side()+"库连接或主表元数据读取失败，请检查连接、权限和超时设置");
    }

    private void release(Database database) {
        Connection connection=connections.remove(database);
        if (connection!=null) {
            try { connection.close(); } catch (SQLException ignored) { /* Never expose driver diagnostics. */ }
        }
    }

    @Override public void close() {
        List.copyOf(connections.keySet()).forEach(this::release);
    }

    private void explain(Connection connection, ConfigurationQuery query, boolean oracle) {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.execute((oracle ? "EXPLAIN PLAN FOR " : "EXPLAIN ")+query.statement());
        } catch (SQLException error) {
            String state = error.getSQLState();
            boolean unknown = "42703".equals(state) || "42S22".equals(state) || "42122".equals(state)
                || error.getErrorCode()==904 || error.getErrorCode()==1054;
            String reason = sharedReport ? reportReason(error,unknown)
                : (unknown ? "查询字段在表中不存在。":"")+diagnostic(error);
            throw ApiException.badRequest(unknown ? "SQL_FIELD_NOT_FOUND":"SQL_EXPLAIN_FAILED",
                query.side()+" SQL EXPLAIN 校验失败，"+reason);
        }
    }

    // Reports can be shared. Even the first line of a driver error can include a literal, login or host.
    static String reportReason(SQLException error, boolean unknownColumn) {
        if (unknownColumn) {
            var match = MISSING_COLUMN.matcher(error.getMessage()==null ? "" : error.getMessage());
            String name = match.find() ? " "+match.group(1)+" " : "";
            return "查询字段"+name+"在表中不存在，请核对列名";
        }
        String state = error.getSQLState();
        if ("42501".equals(state) || error.getErrorCode()==1142 || error.getErrorCode()==1031)
            return "当前连接权限不足，请核对查询和执行计划权限";
        if ("42P01".equals(state) || "42S02".equals(state)) return "找不到表或视图，请核对表名和模式";
        if (state!=null && state.startsWith("22")) return "值或类型不匹配，请核对字段类型和查询条件";
        return "请在编辑页解析 SQL，检查语法、字段类型和数据库权限";
    }

    static String diagnostic(SQLException error) {
        String message = error.getMessage();
        if (message==null || message.isBlank()) return "请检查查询语法与数据库权限";
        // H2 and some Oracle drivers append the entire statement. Connection failures may include URLs.
        String first = message.split("(?i)\\R|;?\\s*SQL statement:|,\\s*(?:Original)?Sql\\s*=|\\bPosition\\s*:",2)[0]
            .replaceAll("(?i)jdbc:\\S+","[已隐藏]")
            .replaceAll("(?i)\\b(password|passwd|pwd|secret|token)\\s*[:=]\\s*('[^']*'|\"[^\"]*\"|[^\\s,]+)","$1=***")
            .replaceAll("(?i)\\b(?:EXPLAIN\\s+)?SELECT\\s+.*","[查询已省略]").strip();
        return first.length()>350 ? first.substring(0,350)+"…" : first;
    }

    private static Map<String,Column> columns(Connection connection, String sql, ConfigurationQuery query) throws SQLException {
        var fields = new LinkedHashMap<String,Column>();
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.setMaxRows(1);
            try (var rows = statement.executeQuery(sql+" WHERE 1=0")) {
                var metadata = rows.getMetaData();
                for (int i=1;i<=metadata.getColumnCount();i++) {
                    String label = metadata.getColumnLabel(i);
                    if (label==null || label.isBlank()) throw query.unknown("（未命名）");
                    var field = new Column(label,i);
                    if (fields.putIfAbsent(canonical(label),field)!=null)
                        throw ApiException.badRequest("DUPLICATE_FIELD_NAME",query.side()+" SQL 查询字段重复 "+label);
                }
            }
        }
        return fields;
    }
}
