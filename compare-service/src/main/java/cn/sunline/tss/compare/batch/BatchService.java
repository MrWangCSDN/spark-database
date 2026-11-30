package cn.sunline.tss.compare.batch;

import cn.sunline.tss.compare.ControlPlaneLock;
import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.JobLauncher;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.api.PageResult;
import cn.sunline.tss.compare.configuration.CacheReloader;
import cn.sunline.tss.compare.database.JdbcCurrentSchemaPolicy;
import cn.sunline.tss.compare.task.TaskDatabaseContext;
import cn.sunline.tss.compare.task.TaskSummary;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class BatchService {
    private static final int MAX_BATCH_SIZE = 5000;
    private static final int MAX_AUTOMATIC_CONNECTIONS = 2;
    private static final Pattern SIMPLE = Pattern.compile("[A-Za-z0-9_.-]{1,20}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern FINGERPRINT = Pattern.compile("[a-f0-9]{64}");
    private static final Set<String> STATUSES = Set.of("ALL", "WAITING", "RUNNING", "CONSISTENT", "DIFFERENCE", "FAILED", "CANCELLED", "OTHER");
    private static final Set<String> FIELD_TYPES = Set.of("1", "2", "3", "4");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private final BatchRepository repository;
    private final CacheReloader cache;
    private final Environment environment;
    private final JobLauncher launcher;
    private final boolean fieldMatchByName;
    private final ObjectMapper mapper = new ObjectMapper();

    public BatchService(BatchRepository repository, CacheReloader cache, Environment environment, JobLauncher launcher) {
        this(repository,cache,environment,launcher,false);
    }

    @Autowired
    public BatchService(BatchRepository repository, CacheReloader cache, Environment environment, JobLauncher launcher,
            @Value("${compare.field-match-by-name:true}") boolean fieldMatchByName) {
        this.repository = repository;
        this.cache = cache;
        this.environment = environment;
        this.launcher = launcher;
        this.fieldMatchByName = fieldMatchByName;
    }

    public BatchPreview preview(BatchRequest request) {
        return ControlPlaneLock.call(() -> prepare(normalize(request)).preview());
    }

    public BatchSummary create(BatchRequest request) {
        return ControlPlaneLock.call(() -> {
            NormalizedRequest normalized = normalize(request);
            if (request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()
                || request.previewFingerprint() == null || !FINGERPRINT.matcher(request.previewFingerprint()).matches()) {
                throw invalid("提交必须包含有效的请求标识和预检指纹，请重新预检");
            }
            // The preview belongs to the submission: a changed preview cannot reuse a previous request ID.
            String requestHash = hash(List.of(normalized, request.previewFingerprint()));
            var previous = repository.findRequest(request.requestId());
            if (previous != null) {
                if (!previous.requestHash().equals(requestHash)) {
                    throw ApiException.conflict("BATCH_REQUEST_CONFLICT", "该请求标识已用于其他批次内容，请重新发起");
                }
                return find(previous.batchId());
            }
            return repository.inTransaction(() -> {
                PreparedBatch prepared;
                try {
                    prepared = prepare(normalized);
                } catch (ApiException exception) {
                    if (Set.of("EMPTY_BATCH", "BATCH_TOO_LARGE", "BATCH_NOT_FOUND", "INVALID_BATCH_REQUEST",
                        "BATCH_CONNECTIONS_REQUIRED", "BATCH_DATABASE_NOT_FOUND", "CONFIGURATION_INCOMPLETE",
                        "CURRENT_SCHEMA_REQUIRED").contains(exception.code())) {
                        throw stalePreview();
                    }
                    throw exception;
                }
                if (!prepared.preview().fingerprint().equals(request.previewFingerprint())) {
                    throw stalePreview();
                }
                if (prepared.preview().blockedCount() > 0) {
                    throw ApiException.conflict("BATCH_NOT_READY", "存在不可执行项，请修复或明确排除后重新预检");
                }
                try {
                    cache.reload();
                } catch (RuntimeException exception) {
                    throw ApiException.conflict("BATCH_CACHE_REFRESH_FAILED", "配置缓存刷新失败，未创建任务，请检查配置后重试");
                }
                String id = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
                repository.insert(id, request.requestId(), requestHash, prepared.preview().taskBusinessDate(),
                    prepared.preview().verifyBusinessDate(), normalized.sourceBatchId(), LocalDateTime.now().format(TIMESTAMP), prepared.items());
                return find(id);
            });
        });
    }

    public BatchSummary find(String id) {
        if (id == null || !SIMPLE.matcher(id).matches()) throw ApiException.notFound("BATCH_NOT_FOUND", "核对批次不存在");
        var batch = repository.find(id);
        if (batch == null) throw ApiException.notFound("BATCH_NOT_FOUND", "核对批次不存在");
        return batch;
    }

    public BatchSummary cancel(String id) {
        find(id);
        BatchSummary result=repository.inTransaction(() -> {
            repository.cancel(id);
            return repository.find(id);
        });
        launcher.cancelBatch(id);
        return result;
    }

    public PageResult<BatchSummary> list(int page, int size) {
        validatePage(page, size);
        return repository.list(page, size);
    }

    public PageResult<TaskSummary> tasks(String id, String status, int page, int size) {
        validatePage(page, size);
        if (status == null || !STATUSES.contains(status)) throw invalid("不支持的任务状态筛选");
        find(id);
        return repository.tasks(id, status, page, size);
    }

    public RuntimeSettings runtime() {
        return new RuntimeSettings(environment.getProperty("tssveritask.executor.thread.enable", Boolean.class, true),
            environment.getProperty("tssveritask.executor.thread.maxPoolSize", Integer.class, 1), MAX_BATCH_SIZE);
    }

    private PreparedBatch prepare(NormalizedRequest request) {
        String date = request.taskBusinessDate();
        String verifyDate = request.verifyBusinessDate();
        var sourceItems = new HashMap<Long, BatchRepository.SourceItem>();
        List<Long> ids;
        if ("FAILED".equals(request.scope())) {
            BatchSummary source = find(request.sourceBatchId());
            date = source.taskBusinessDate();
            verifyDate = source.verifyBusinessDate();
            var failed = repository.failedItems(source.batchId());
            failed.forEach(item -> sourceItems.put(item.index(), item));
            ids = failed.stream().map(BatchRepository.SourceItem::index).toList();
        } else {
            ids = "ALL".equals(request.scope()) ? repository.allConfigurationIds() : request.configurationIds();
        }
        if (ids.size() > MAX_BATCH_SIZE) throw tooLarge();
        var selected = new TreeSet<>(ids);
        if (!selected.containsAll(request.excludedIds())) throw invalid("排除项已不在执行范围，请重新选择执行范围");
        selected.removeAll(request.excludedIds());
        if (selected.isEmpty()) throw ApiException.badRequest("EMPTY_BATCH", "没有可发起的配置或失败项，请调整执行范围");
        ids = new ArrayList<>(selected);
        var databases = request.useConfigurationDatabases() ? automaticDatabases()
            : repository.databases(request.originDatabaseId(), request.destinationDatabaseId());
        var explicitConnections = request.useConfigurationDatabases() ? null : connectionSelection(
            requireEndpoint(databases.get(request.originDatabaseId()), "原侧"),
            requireEndpoint(databases.get(request.destinationDatabaseId()), "目标侧"));
        var configuredConnections = new HashMap<BatchRepository.ConnectionDefaults, ConnectionSelection>();
        var configurations = repository.configurations(ids);
        var active = repository.activeConfigurationIds(ids, date);
        var prepared = new ArrayList<BatchRepository.PreparedItem>();
        var unresolvedConnections = new TreeMap<Long, String>();
        int blocked = 0;
        int changed = 0;
        for (long id : ids) {
            var configuration = configurations.get(id);
            var source = sourceItems.get(id);
            String time = source == null ? request.timeNode() : source.timeNode();
            if (time == null && configuration != null) time = configuration.value("BCOMP_TIME_NODE");
            String itemDate = source == null ? verifyDate : source.verifyDate();
            var connections = explicitConnections;
            if (connections == null && configuration != null) {
                connections = configuredConnections.computeIfAbsent(configuration.connectionDefaults(),
                    defaults -> resolveDefaultConnections(defaults, databases));
            }
            var context = connections == null ? null : connections.context();
            if (connections != null && context == null) unresolvedConnections.put(id, connections.hash());
            String configurationHash = hash(Arrays.asList(configuration == null ? "missing:" + id : configuration,
                context == null ? null : connections.hash()));
            // Before connection snapshots existed, batch items hashed the configuration's default endpoints.
            boolean comparable = source != null && source.hasConnectionSnapshot() && source.configurationHash() != null
                && FINGERPRINT.matcher(source.configurationHash()).matches();
            boolean configurationChanged = comparable && !configurationHash.equals(source.configurationHash());
            Issue issue = validateConfiguration(configuration, time, itemDate);
            if (issue == null && connections != null) issue = connections.issue();
            if (issue == null && active.contains(id)) issue = new Issue("TASK_ALREADY_ACTIVE", "相同配置和业务日期已有等待或运行任务，请等待结束");
            String name = configuration == null ? (source == null ? "配置 #" + id : source.name()) : configuration.value("BCOMP_NAME");
            if (blank(name)) name = "配置 #" + id;
            String module = configuration == null ? (source == null ? null : source.module()) : configuration.value("BCOMP_MODULE");
            var item = new BatchPreviewItem(id, name, module, time, itemDate, issue == null,
                issue == null ? null : issue.code(), issue == null ? null : issue.message(),
                configurationChanged, source != null && !comparable);
            prepared.add(new BatchRepository.PreparedItem(item, configurationHash, context));
            if (issue != null) blocked++;
            if (configurationChanged) changed++;
        }
        var fingerprintInputs = new ArrayList<Object>(Arrays.asList(request, date, verifyDate, prepared));
        if (request.useConfigurationDatabases()) {
            fingerprintInputs.add(databases.keySet());
            fingerprintInputs.add(unresolvedConnections);
        }
        String fingerprint = hash(fingerprintInputs);
        // Prepared items already hash their connection context. Add the API field after hashing to preserve manual previews.
        var preview = new BatchPreview(fingerprint, date, verifyDate, prepared.size(), prepared.size()-blocked, blocked, changed,
            prepared.stream().map(item -> item.preview().withDatabaseContext(item.databaseContext())).toList(),
            uniformDatabaseContext(prepared));
        return new PreparedBatch(preview, prepared);
    }

    private Map<Long, BatchRepository.DatabaseEndpoint> automaticDatabases() {
        var databases = repository.databaseInventory(MAX_AUTOMATIC_CONNECTIONS + 1);
        if (databases.isEmpty()) {
            throw ApiException.badRequest("BATCH_CONNECTIONS_REQUIRED", "暂无数据库连接，请先配置数据库连接");
        }
        if (databases.size() > MAX_AUTOMATIC_CONNECTIONS) {
            throw ApiException.badRequest("BATCH_CONNECTIONS_REQUIRED", "请选择原侧和目标侧数据库连接");
        }
        return databases;
    }

    private ConnectionSelection resolveDefaultConnections(BatchRepository.ConnectionDefaults defaults,
        Map<Long, BatchRepository.DatabaseEndpoint> databases) {
        long originId = positiveNumber(defaults.originId());
        long destinationId = positiveNumber(defaults.destinationId());
        var origin = databases.get(originId);
        var destination = databases.get(destinationId);
        try {
            return connectionSelection(requireDefaultEndpoint(originId, origin, "原侧"),
                requireDefaultEndpoint(destinationId, destination, "目标侧"));
        } catch (ApiException exception) {
            String unresolvedHash = hash(Arrays.asList(defaults, origin, destination));
            return new ConnectionSelection(null, unresolvedHash, new Issue(exception.code(), exception.getMessage()));
        }
    }

    private BatchRepository.DatabaseEndpoint requireDefaultEndpoint(long id, BatchRepository.DatabaseEndpoint endpoint, String side) {
        if (id <= 0) {
            throw ApiException.unprocessable("CONFIGURATION_INCOMPLETE", side + "默认数据库连接编号缺失或不合法，请检查核对配置", null);
        }
        if (endpoint == null) {
            throw ApiException.unprocessable("BATCH_DATABASE_NOT_FOUND", side + "默认数据库连接已不存在，请检查核对配置", null);
        }
        return requireEndpoint(endpoint, side);
    }

    private ConnectionSelection connectionSelection(BatchRepository.DatabaseEndpoint origin, BatchRepository.DatabaseEndpoint destination) {
        var context = new TaskDatabaseContext(origin.id(), origin.name(), destination.id(), destination.name());
        return new ConnectionSelection(context, hash(List.of(origin, destination)), null);
    }

    private static TaskDatabaseContext uniformDatabaseContext(List<BatchRepository.PreparedItem> items) {
        var first = items.get(0).databaseContext();
        if (first != null && items.stream().allMatch(item -> first.equals(item.databaseContext()))) return first;
        return null;
    }

    private BatchRepository.DatabaseEndpoint requireEndpoint(BatchRepository.DatabaseEndpoint endpoint, String side) {
        if (endpoint == null) {
            throw ApiException.unprocessable("BATCH_DATABASE_NOT_FOUND", side + "数据库连接已不存在，请重新选择", null);
        }
        var connection = endpoint.connection();
        if (blank(endpoint.name()) || blank(connection.url()) || blank(connection.user()) || blank(connection.driver())) {
            throw ApiException.unprocessable("CONFIGURATION_INCOMPLETE", side + "数据库连接配置不完整，请检查名称、地址、用户和驱动", null);
        }
        try {
            JdbcCurrentSchemaPolicy.requireValid(connection.url(), connection.driver());
        } catch (ApiException exception) {
            throw ApiException.unprocessable(exception.code(), side + exception.getMessage(), null);
        }
        if (!usableCredentials(connection)) {
            throw ApiException.unprocessable("CONFIGURATION_INCOMPLETE", side + "数据库连接凭据不可用，请检查密码及加密配置", null);
        }
        return endpoint;
    }

    private static boolean usableCredentials(Database connection) {
        if (!"1".equals(connection.encryption())) return connection.password() != null;
        if (blank(connection.password()) || blank(connection.key())) return false;
        try {
            connection.plaintextPassword();
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    private Issue validateConfiguration(BatchRepository.Configuration configuration, String timeNode, String verifyDate) {
        if (configuration == null) return new Issue("CONFIGURATION_NOT_FOUND", "当前核对配置已不存在，请恢复配置或明确排除此项");
        try {
            cn.sunline.tss.compare.configuration.MaxPartitionNum.fromMetadata(configuration.value("BCOMP_MAX_PARTITION_NUM"));
        } catch(ApiException error) {
            return new Issue(error.code(),error.getMessage());
        }
        if (blank(configuration.value("BCOMP_NAME")) || blank(configuration.value("BCOMP_STATE"))
            || (!blank(configuration.value("BCOMP_DATE_MODE")) && !Set.of("1", "2").contains(configuration.value("BCOMP_DATE_MODE")))
            || blank(configuration.value("ORIG_SQL")) || blank(configuration.value("DEST_SQL"))
            || configuration.fields().isEmpty()) return incomplete();
        if (timeNode == null || !SIMPLE.matcher(timeNode).matches()) return new Issue("INVALID_TIME_NODE", "缺少有效时点，请填写统一时点或修正配置（1～20位字母、数字、点、下划线或横线）");
        if ("2".equals(configuration.value("BCOMP_DATE_MODE")) && !validDate(verifyDate)) return incomplete();
        var oldPositions = new HashSet<Long>();
        var newPositions = new HashSet<Long>();
        var names = new HashSet<String>();
        int keys = 0;
        for (var field : configuration.fields()) {
            if (blank(field.get("FIELD_NAME")) || !FIELD_TYPES.contains(valueOrEmpty(field.get("FIELD_TYPE")))) {
                return new Issue("INVALID_FIELD", "字段名称或类型不合法");
            }
            if (fieldMatchByName) {
                if (!names.add(field.get("FIELD_NAME").toString().trim().toLowerCase(Locale.ROOT))) {
                    return new Issue("DUPLICATE_FIELD_NAME", "字段英文名必须唯一（不区分大小写）");
                }
            } else {
                long oldPosition = positiveNumber(field.get("FIELD_OLD_INDEX"));
                long newPosition = positiveNumber(field.get("FIELD_NEW_INDEX"));
                if (oldPosition <= 0 || newPosition <= 0 || !oldPositions.add(oldPosition) || !newPositions.add(newPosition)) {
                    return new Issue("INVALID_FIELD", "两侧字段位置必须为正整数且各自唯一");
                }
            }
            if ("1".equals(field.get("FIELD_INDEX_FLAG"))) keys++;
        }
        if (keys == 0) return new Issue("BUSINESS_KEY_REQUIRED", "至少需要配置一个主键或业务核对键字段");
        return null;
    }

    private NormalizedRequest normalize(BatchRequest request) {
        if (request == null || request.scope() == null || !Set.of("ALL", "SELECTED", "FAILED").contains(request.scope())) throw invalid("请选择全部配置、指定配置或失败项");
        Long originId = request.originDatabaseId();
        Long destinationId = request.destinationDatabaseId();
        boolean useConfigurationDatabases = Boolean.TRUE.equals(request.useConfigurationDatabases());
        if (useConfigurationDatabases) {
            if (originId != null || destinationId != null) throw invalid("沿用配置连接时不能同时选择数据库连接");
        } else {
            if (originId == null || destinationId == null) {
                throw ApiException.badRequest("BATCH_CONNECTIONS_REQUIRED", "请选择原侧和目标侧数据库连接");
            }
            if (originId <= 0 || destinationId <= 0) throw invalid("数据库连接编号必须为正整数");
        }
        List<Long> ids = normalizeIds(request.configurationIds());
        List<Long> excluded = normalizeIds(request.excludedIds());
        String date = trimToNull(request.taskBusinessDate());
        String verifyDate = trimToNull(request.verifyBusinessDate());
        String time = trimToNull(request.timeNode());
        String source = trimToNull(request.sourceBatchId());
        if ("FAILED".equals(request.scope())) {
            if (source == null || !SIMPLE.matcher(source).matches() || date != null || verifyDate != null || time != null || !ids.isEmpty()) {
                throw invalid("失败项重发必须指定原批次，并沿用原日期、核验日期和每项时点");
            }
        } else {
            if (!validDate(date) || (verifyDate != null && !validDate(verifyDate))) throw invalid("请填写有效的8位业务日期和核验日期（YYYYMMDD）");
            if (verifyDate == null) verifyDate = date;
            if (source != null) throw invalid("只有失败项重发可以指定原批次");
            if ("ALL".equals(request.scope()) && !ids.isEmpty()) throw invalid("全部范围无需指定配置编号");
            if ("SELECTED".equals(request.scope()) && ids.isEmpty()) throw ApiException.badRequest("EMPTY_BATCH", "请至少选择一项核对配置");
            if (time != null && !SIMPLE.matcher(time).matches()) throw invalid("统一时点必须为1～20位字母、数字、点、下划线或横线");
        }
        return new NormalizedRequest(request.scope(), ids, excluded, date, verifyDate, time, source, originId, destinationId,
            useConfigurationDatabases);
    }

    private static List<Long> normalizeIds(List<Long> values) {
        if (values == null) return List.of();
        if (values.size() > MAX_BATCH_SIZE) throw tooLarge();
        var unique = new TreeSet<Long>();
        for (Long value : values) {
            if (value == null || value <= 0) throw invalid("配置编号必须为正整数");
            unique.add(value);
        }
        return List.copyOf(unique);
    }

    private String hash(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8)));
        } catch (JsonProcessingException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算批次指纹", exception);
        }
    }
    private static boolean validDate(String value) {
        if (value == null || !value.matches("[0-9]{8}")) return false;
        try { LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE); return true; }
        catch (DateTimeParseException exception) { return false; }
    }
    private static long positiveNumber(String value) {
        try { return Long.parseLong(value); }
        catch (NumberFormatException exception) { return -1; }
    }
    private static void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw ApiException.badRequest("INVALID_PAGE", "分页参数不合法");
    }
    private static String trimToNull(String value) { return blank(value) ? null : value.trim(); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String valueOrEmpty(String value) { return value == null ? "" : value; }
    private static Issue incomplete() { return new Issue("CONFIGURATION_INCOMPLETE", "核对基本信息、查询SQL或字段不完整"); }
    private static ApiException invalid(String message) { return ApiException.badRequest("INVALID_BATCH_REQUEST", message); }
    private static ApiException stalePreview() {
        return ApiException.conflict("BATCH_PREVIEW_STALE", "配置、数据库连接、任务状态或执行范围已变化，请重新预检");
    }
    private static ApiException tooLarge() { return ApiException.badRequest("BATCH_TOO_LARGE", "单个批次最多允许5000项，请分批发起"); }

    public record RuntimeSettings(boolean tasksEnabled, int concurrency, int maxBatchSize) {}
    private record NormalizedRequest(String scope, List<Long> configurationIds, List<Long> excludedIds,
                                     String taskBusinessDate, String verifyBusinessDate, String timeNode, String sourceBatchId,
                                     Long originDatabaseId, Long destinationDatabaseId,
                                     @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean useConfigurationDatabases) {}
    private record PreparedBatch(BatchPreview preview, List<BatchRepository.PreparedItem> items) {}
    private record ConnectionSelection(TaskDatabaseContext context, String hash, Issue issue) {}
    private record Issue(String code, String message) {}
}
