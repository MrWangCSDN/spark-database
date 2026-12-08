package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.result.FullArchiveCleanup;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Component
class FilterStore implements AutoCloseable {
    final JdbcTemplate jdbc;
    final TransactionTemplate tx;
    final TransactionTemplate reads;
    final MetadataSqlDialect dialect;
    final Clock clock;
    final int rowThreads;
    final FilterBuildScheduler builds;
    // Raw archive strings must survive intact, including text beyond Jackson's default string limit.
    final ObjectMapper json = new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build()).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT);

    @Autowired FilterStore(DataSource ds, MetadataSqlDialect dialect, @Value("${compare.jdbc-query-timeout-seconds:30}") int timeout,
                           @Value("${compare.filter.row-threads:2}") int rowThreads,
                           @Value("${compare.filter.max-concurrent-runs:2}") int maxConcurrentRuns) {
        this(ds, dialect, Clock.systemDefaultZone(), rowThreads, maxConcurrentRuns);
        jdbc.setQueryTimeout(timeout);
    }
    FilterStore(DataSource ds, MetadataSqlDialect dialect, Clock clock) {
        this(ds, dialect, clock, 2, 2);
    }
    FilterStore(DataSource ds, MetadataSqlDialect dialect, Clock clock, int rowThreads, int maxConcurrentRuns) {
        if (rowThreads < 1) throw new IllegalArgumentException("BD_FILTER_ROW_THREADS must be a positive integer");
        if (maxConcurrentRuns < 1) throw new IllegalArgumentException("BD_FILTER_MAX_CONCURRENT_RUNS must be a positive integer");
        this.clock = clock;
        this.dialect = dialect;
        this.rowThreads = rowThreads;
        this.builds = new FilterBuildScheduler(maxConcurrentRuns);
        jdbc = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Override @PreDestroy
    public void close() { builds.close(); }

    String now() { return LocalDateTime.now(clock).format(TIME); }
    String cutoff() { return FullArchiveCleanup.cutoff(clock); }

    String encode(Object object) {
        try { return json.writeValueAsString(object); }
        catch (JsonProcessingException e) { throw new IllegalStateException("过滤结果无法序列化", e); }
    }
    JsonNode tree(String data, String code) {
        if (data != null) {
            try {
                JsonNode value=json.readTree(data);
                if (value != null && !value.isMissingNode()) return value;
            } catch (JsonProcessingException ignored) { /* Return the stable error without exposing raw data. */ }
        }
        throw corrupt(code);
    }
    static ApiException corrupt(String code) {
        return ApiException.unprocessable(code,"归档或过滤版本的数据格式无效",null);
    }
    List<String> strings(String data, boolean nullableItems, String code) {
        JsonNode array = tree(data,code);
        if (!array.isArray()) throw corrupt(code);
        var values=new ArrayList<String>(array.size());
        for (JsonNode item : array) {
            if (item.isTextual()) values.add(item.textValue());
            else if (nullableItems && item.isNull()) values.add(null);
            else throw corrupt(code);
        }
        return values;
    }
    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static void checkPage(int page,int size) {
        if (page<0 || size<1 || size>100) throw ApiException.badRequest("INVALID_FILTER_REQUEST","分页参数无效");
    }
}
