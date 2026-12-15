package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.configuration.TssExportValidation.Issue;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.TreeMap;

@Service
class TssConfigurationExporter {
    // Only these two records belong to the V1 wire format. Connection and reviser details stay outside it.
    private record Field(String name, String type, String memo, Long oldIndex, Long newIndex, boolean key) {
        FieldRule rule() {
            return new FieldRule(name,type,memo,oldIndex==null ? 0 : oldIndex,newIndex==null ? 0 : newIndex,
                key ? "1" : "0", "0",null,"0",null,"0");
        }
    }
    private record Configuration(String sourceTableName, String comparisonCode, String configurationName,
                                 int partitionNum, int sampleLimit, int maxPartitionNum,
                                 String origSql, String destSql, List<Field> fields) {}

    private record Saved(BasicConfiguration basic, long origin, long target, String origSql, String destSql,
                         String mapping, List<Field> fields, String reviserName, String reviserUsername) {
        ConfigurationCommand command() {
            var recordQuery = ConfigurationRepository.readMapping(mapping);
            if (recordQuery.invalid())
                throw ApiException.badRequest("INVALID_RECORD_QUERY_MAPPING","物理表回查映射格式错误，请重新填写映射或确认恢复自动识别");
            return new ConfigurationCommand(basic, new TableSqlConfiguration(origin,target,origSql,destSql,recordQuery.value()),
                fields.stream().map(Field::rule).toList());
        }

        Configuration payload(String table) {
            return new Configuration(table,basic.name(),
                orDefault(basic.configurationName(),"默认配置"),basic.partitionNum(),basic.sampleLimit(),
                MaxPartitionNum.effective(basic.maxPartitionNum()),origSql,destSql,fields);
        }

        Issue issue(ApiException error) {
            return new Issue(basic.bcompIndex(),basic.name(),orDefault(basic.sourceTableName(),basic.name()),
                orDefault(basic.configurationName(),"默认配置"),basic.module(),reviserName,reviserUsername,
                error.code(),error.getMessage());
        }
    }

    private record Snapshot(List<Saved> rows, Map<Long, Database> databases) {}
    private record Identity(String table, String code) {}

    private static final ObjectWriter JSON = new ObjectMapper().writerFor(Configuration.class);
    private static final byte[] HEADER = "-- BD TSS BACKFILL V1\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PREFIX = "SELECT '".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SUFFIX = "' AS bd_tss_config;\n".getBytes(StandardCharsets.US_ASCII);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final int defaultSampleLimit;
    private final boolean matchByName;

    TssConfigurationExporter(DataSource source, int timeout, int defaultSampleLimit) {
        this(source,timeout,defaultSampleLimit,true);
    }

    @Autowired
    TssConfigurationExporter(DataSource source, @Value("${compare.jdbc-query-timeout-seconds:30}") int timeout,
                             @Value("${compare.result.detail-limit:100}") int defaultSampleLimit,
                             @Value("${compare.field-match-by-name:true}") boolean matchByName) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(timeout);
        snapshot = new TransactionTemplate(new DataSourceTransactionManager(source));
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        this.defaultSampleLimit = defaultSampleLimit;
        this.matchByName = matchByName;
    }

    byte[] export() {
        var saved = snapshot.execute(status -> readSnapshot());
        if (saved.rows().isEmpty()) {
            throw ApiException.notFound("NO_TSS_CONFIGURATIONS", "没有可导出的库表核对配置");
        }

        // No control-plane lock or open metadata transaction during business JDBC calls.
        var issues = new TreeMap<Long,Issue>();
        var identities = new HashMap<Identity,Saved>();
        var entries = new ArrayList<Configuration>();
        try (var inspector = ConfigurationSqlInspector.forExport()) {
            for (var row : saved.rows()) {
                try {
                    String table = TssExportValidation.check(row.command(), saved.databases(), matchByName, inspector);
                    var previous = identities.putIfAbsent(new Identity(table,row.basic.name()),row);
                    if (previous!=null) {
                        var duplicate=ApiException.badRequest("DUPLICATE_TSS_CONFIGURATION",
                            "来源表 "+table+" 和固定配置标识重复，请核对是否重复登记或导入");
                        issues.putIfAbsent(previous.basic.bcompIndex(),previous.issue(duplicate));
                        issues.put(row.basic.bcompIndex(),row.issue(duplicate));
                    }
                    entries.add(row.payload(table));
                } catch (ApiException error) {
                    issues.put(row.basic.bcompIndex(),row.issue(error));
                }
            }
        }
        if (!issues.isEmpty()) throw new TssExportValidation.Failed(saved.rows().size(), List.copyOf(issues.values()));
        if (!saved.equals(snapshot.execute(status -> readSnapshot()))) {
            throw ApiException.conflict("TSS_CONFIGURATION_CHANGED","校验期间配置或数据库连接已更改，请重新导出");
        }
        return script(entries);
    }

    private Snapshot readSnapshot() {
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

        var rows = jdbc.query("""
                SELECT c.BCOMP_INDEX, c.BCOMP_NAME, c.SOURCE_TABLE_NAME, c.CONFIGURATION_NAME,
                       COALESCE(c.BCOMP_PARTITION_NUM,1) AS SAVED_PARTITIONS, COALESCE(c.BCOMP_SAMPLE_LIMIT,?) AS SAMPLE_LIMIT,
                       COALESCE(c.BCOMP_MAX_PARTITION_NUM,64) AS MAX_PARTITIONS, c.BCOMP_STATE, c.BCOMP_DATE_MODE,
                       c.BCOMP_MODULE, c.REVISER_NAME, c.REVISER_USERNAME, s.ORIG_DATABASE_ID, s.DEST_DATABASE_ID,
                       s.ORIG_SQL, s.DEST_SQL, s.RECORD_QUERY_CONFIG
                FROM TSS_BCOMP_CONF_NEW c
                LEFT JOIN TSS_BCOMP_TABLE_SQL_NEW s ON s.BCOMP_INDEX=c.BCOMP_INDEX
                WHERE c.BCOMP_TYPE='2' ORDER BY c.BCOMP_INDEX
                """, (rs,n) -> {
            long index = rs.getLong("BCOMP_INDEX");
            var basic = new BasicConfiguration(index,rs.getString("BCOMP_NAME"),rs.getString("BCOMP_MODULE"),
                null,null,null,rs.getString("BCOMP_STATE"),rs.getInt("SAVED_PARTITIONS"),rs.getString("BCOMP_DATE_MODE"),
                rs.getInt("MAX_PARTITIONS"),rs.getString("SOURCE_TABLE_NAME"),rs.getString("CONFIGURATION_NAME"),
                null,rs.getInt("SAMPLE_LIMIT"));
            return new Saved(basic,rs.getLong("ORIG_DATABASE_ID"),rs.getLong("DEST_DATABASE_ID"),
                rs.getString("ORIG_SQL"),rs.getString("DEST_SQL"),rs.getString("RECORD_QUERY_CONFIG"),
                fieldsByIndex.getOrDefault(index,List.of()),rs.getString("REVISER_NAME"),rs.getString("REVISER_USERNAME"));
        }, defaultSampleLimit);
        Map<Long, Database> databases = new HashMap<>();
        jdbc.query("""
                SELECT d.DATABASE_ID,d.DATABASE_URL,d.DATABASE_USER,d.DATABASE_PASSWORD,d.DATABASE_DRIVER,
                       d.DATABASE_ENCRYPTION,d.DATABASE_GENERATERKEY
                FROM TSS_BCOMP_DATABASE_CONFIG_NEW d
                WHERE EXISTS (SELECT 1 FROM TSS_BCOMP_TABLE_SQL_NEW s
                    JOIN TSS_BCOMP_CONF_NEW c ON s.BCOMP_INDEX=c.BCOMP_INDEX
                    WHERE c.BCOMP_TYPE='2' AND d.DATABASE_ID IN (s.ORIG_DATABASE_ID,s.DEST_DATABASE_ID))
                """, (RowCallbackHandler) rs -> databases.put(rs.getLong(1), ConfigurationRepository.readDatabase(rs)));
        return new Snapshot(rows,databases);
    }

    private static byte[] script(List<Configuration> rows) {
        var script = new ByteArrayOutputStream();
        script.writeBytes(HEADER);
        for (var row : rows) {
            try {
                script.writeBytes(PREFIX);
                script.writeBytes(Base64.getEncoder().encode(JSON.writeValueAsBytes(row)));
                script.writeBytes(SUFFIX);
            } catch (JsonProcessingException error) {
                throw ApiException.internal("TSS_CONFIGURATION_EXPORT_FAILED", "生成 TSS 配置脚本失败", error);
            }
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
