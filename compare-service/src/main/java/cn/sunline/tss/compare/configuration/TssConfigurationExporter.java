package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
class TssConfigurationExporter {
    private record Field(String name, String type, String memo, Long oldIndex, Long newIndex, boolean key) {}
    private record Configuration(String sourceTableName, String comparisonCode, String configurationName,
                                 int partitionNum, int sampleLimit, int maxPartitionNum,
                                 String origSql, String destSql, List<Field> fields) {}

    private static final ObjectWriter JSON = new ObjectMapper().writerFor(Configuration.class);
    private static final byte[] HEADER = "-- BD TSS BACKFILL V1\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PREFIX = "SELECT '".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SUFFIX = "' AS bd_tss_config;\n".getBytes(StandardCharsets.US_ASCII);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final int defaultSampleLimit;

    TssConfigurationExporter(DataSource source, @Value("${compare.jdbc-query-timeout-seconds:30}") int timeout,
                             @Value("${compare.result.detail-limit:100}") int defaultSampleLimit) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(timeout);
        snapshot = new TransactionTemplate(new DataSourceTransactionManager(source));
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        this.defaultSampleLimit = defaultSampleLimit;
    }

    byte[] export() {
        return snapshot.execute(status -> readScript());
    }

    private byte[] readScript() {
        Map<Long, List<Field>> fieldsByIndex = new HashMap<>();
        jdbc.query("""
                SELECT f.BCOMP_INDEX, f.FIELD_NAME, f.FIELD_TYPE, f.FIELD_MEMO,
                       f.FIELD_OLD_INDEX, f.FIELD_NEW_INDEX, f.FIELD_INDEX_FLAG
                FROM TSS_BCOMP_FIELD_NEW f
                JOIN TSS_BCOMP_CONF_NEW c ON c.BCOMP_INDEX=f.BCOMP_INDEX
                WHERE c.BCOMP_TYPE='2'
                ORDER BY f.BCOMP_INDEX, f.FIELD_OLD_INDEX, f.FIELD_NEW_INDEX, f.FIELD_NAME
                """, (RowCallbackHandler) rs -> fieldsByIndex.computeIfAbsent(rs.getLong(1), index -> new ArrayList<>())
                .add(new Field(rs.getString(2), rs.getString(3), rs.getString(4),
                    nullablePosition(rs, 5), nullablePosition(rs, 6), "1".equals(rs.getString(7)))));

        var script = new ByteArrayOutputStream();
        script.writeBytes(HEADER);
        jdbc.query("""
                SELECT c.BCOMP_INDEX, c.BCOMP_NAME, c.SOURCE_TABLE_NAME, c.CONFIGURATION_NAME,
                       COALESCE(c.BCOMP_PARTITION_NUM,1), COALESCE(c.BCOMP_SAMPLE_LIMIT,?),
                       c.BCOMP_MAX_PARTITION_NUM, s.ORIG_SQL, s.DEST_SQL
                FROM TSS_BCOMP_CONF_NEW c
                LEFT JOIN TSS_BCOMP_TABLE_SQL_NEW s ON s.BCOMP_INDEX=c.BCOMP_INDEX
                WHERE c.BCOMP_TYPE='2' ORDER BY c.BCOMP_INDEX
                """, (RowCallbackHandler) rs -> {
            long index = rs.getLong(1);
            String code = rs.getString(2);
            String origSql = rs.getString(8);
            String destSql = rs.getString(9);
            var fields = fieldsByIndex.remove(index);
            if (code == null || code.isBlank() || fields == null ||
                origSql == null || origSql.isBlank() || destSql == null || destSql.isBlank()) {
                throw ApiException.unprocessable("INCOMPLETE_TSS_CONFIGURATION",
                    "配置 #" + index + " 的标识、查询或字段不完整，无法导出", null);
            }
            var record = new Configuration(orDefault(rs.getString(3), code), code,
                orDefault(rs.getString(4), "默认配置"), rs.getInt(5), rs.getInt(6),
                MaxPartitionNum.fromMetadata(rs.getObject(7)), origSql, destSql, fields);
            try {
                script.writeBytes(PREFIX);
                script.writeBytes(Base64.getEncoder().encode(JSON.writeValueAsBytes(record)));
                script.writeBytes(SUFFIX);
            } catch (JsonProcessingException error) {
                throw ApiException.internal("TSS_CONFIGURATION_EXPORT_FAILED", "生成 TSS 配置脚本失败", error);
            }
        }, defaultSampleLimit);
        if (script.size() == HEADER.length) {
            throw ApiException.notFound("NO_TSS_CONFIGURATIONS", "没有可导出的库表核对配置");
        }
        return script.toByteArray();
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Long nullablePosition(ResultSet row, int column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }
}
