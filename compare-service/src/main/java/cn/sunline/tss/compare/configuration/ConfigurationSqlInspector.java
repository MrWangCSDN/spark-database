package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.database.BusinessJdbc;
import cn.sunline.tss.compare.database.JdbcCurrentSchemaPolicy;
import cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.KeyOption;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

/** One short-lived connection per side. Never execute the submitted SELECT as a data query. */
final class ConfigurationSqlInspector {
    static final int TIMEOUT_SECONDS = 10;

    record Column(String label, int position) {}
    record Side(String resolvedTable, boolean caseSensitive, Map<String,Column> columns,
                Map<String,ConfigurationQuery.Projection> projections, List<KeyOption> keys) {
        boolean sameMainTable(Side other) {
            return resolvedTable.equals(other.resolvedTable)
                || (!caseSensitive && !other.caseSensitive && resolvedTable.equalsIgnoreCase(other.resolvedTable));
        }
    }

    static Side inspect(Database database, ConfigurationQuery query, boolean readKeys) {
        JdbcCurrentSchemaPolicy.requireValid(database.url(),database.driver());
        try (var connection = BusinessJdbc.open(database)) {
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
                var projections = query.projections(main.values().stream().map(Column::label).toList(),identifier);
                var output = columns(connection,query.statement(),query);
                if (!projections.keySet().equals(output.keySet())) {
                    throw ApiException.badRequest("INVALID_CONFIGURATION_SQL",query.side()+" SQL 返回字段与解析结果不一致，请明确指定查询字段");
                }
                List<KeyOption> keys = readKeys ? ConfigurationTableKeys.read(connection,query,product,mysql,identifier) : List.of();
                // An explicitly quoted identifier can name a different table from its unquoted spelling.
                String resolved = identifier.apply(query.table().getName());
                boolean exact = metadata.supportsMixedCaseIdentifiers()
                    || !resolved.equals(identifier.apply(query.mainTableName()));
                return new Side(resolved, exact, output, projections, keys);
            } finally {
                connection.rollback();
            }
        } catch (ApiException error) {
            throw error;
        } catch (Exception | LinkageError failure) {
            throw ApiException.badRequest("SQL_DATABASE_UNAVAILABLE",query.side()+"库连接或主表元数据读取失败，请检查连接、权限和超时设置");
        }
    }

    private static void explain(Connection connection, ConfigurationQuery query, boolean oracle) {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.execute((oracle ? "EXPLAIN PLAN FOR " : "EXPLAIN ")+query.statement());
        } catch (SQLException error) {
            String state = error.getSQLState();
            boolean unknown = "42703".equals(state) || "42S22".equals(state) || "42122".equals(state)
                || error.getErrorCode()==904 || error.getErrorCode()==1054;
            String prefix = query.side()+" SQL EXPLAIN 校验失败，"+(unknown ? "查询字段在表中不存在。":"");
            throw ApiException.badRequest(unknown ? "SQL_FIELD_NOT_FOUND":"SQL_EXPLAIN_FAILED",prefix+diagnostic(error));
        }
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
