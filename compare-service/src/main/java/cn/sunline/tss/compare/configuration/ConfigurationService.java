package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.api.PageResult;
import cn.sunline.tss.compare.storage.FullSampleStorageStatus;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
public class ConfigurationService {
    private static final Set<String> TYPES=Set.of("1","2","3","4");
    private final ConfigurationRepository repository;
    private final CacheReloader cache;
    private final ConfigurationSqlAnalyzer sqlAnalyzer;
    private final long maxImportBytes;
    private final boolean fieldMatchByName;
    private final AxonConfigScriptParser scriptParser=new AxonConfigScriptParser();
    public ConfigurationService(ConfigurationRepository repository,CacheReloader cache){this(repository,cache,52_428_800L);}
    public ConfigurationService(ConfigurationRepository repository,CacheReloader cache,long maxImportBytes){this(repository,cache,maxImportBytes,false);}
    @Autowired public ConfigurationService(ConfigurationRepository repository,CacheReloader cache,@Value("${compare.config-import-max-bytes:52428800}")long maxImportBytes,@Value("${compare.field-match-by-name:true}")boolean fieldMatchByName){this.repository=repository;this.sqlAnalyzer=new ConfigurationSqlAnalyzer(repository);this.cache=cache;this.maxImportBytes=maxImportBytes;this.fieldMatchByName=fieldMatchByName;}

    public PageResult<BasicConfiguration> list(int page,int size){return list(page,size,null);}
    public PageResult<BasicConfiguration> list(int page,int size,String keyword){return list(page,size,keyword,false);}
    public PageResult<BasicConfiguration> list(int page,int size,String keyword,boolean fullOnly){
        if(page<0||size<1||size>100)throw ApiException.badRequest("INVALID_PAGE","分页参数不合法");
        String normalized=keyword==null?null:keyword.trim();
        if(normalized!=null&&normalized.isBlank())normalized=null;
        if(normalized!=null&&normalized.length()>100)throw ApiException.badRequest("INVALID_CONFIGURATION_QUERY","配置名称关键词最多100字符");
        return repository.list(page,size,normalized,fullOnly);
    }
    public ConfigurationDetail find(long index){var value=repository.find(index);if(value==null)throw ApiException.notFound("CONFIGURATION_NOT_FOUND","核对配置不存在");return value;}

    public FullSampleStorageStatus fullSampleStorage(long index) {
        return repository.fullStorage().status(index);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void prepareFullSampleTables() {
        repository.fullStorage().prepareAll();
    }

    public ConfigurationSqlAnalysis analyzeSql(ConfigurationCommand command) {
        return sqlAnalyzer.inspect(command).analysis();
    }

    public ConfigurationSaveResult create(ConfigurationCommand command) {
        return save(null,command);
    }

    public ConfigurationSaveResult update(long index, ConfigurationCommand command) {
        if (command==null || command.basic()==null || index!=command.basic().bcompIndex())
            throw ApiException.badRequest("CONFIGURATION_ID_MISMATCH","路径编号与请求编号不一致");
        return save(index,command);
    }

    private ConfigurationSaveResult save(Long index, ConfigurationCommand command) {
        validateBasic(command);
        if (command.fields()!=null) validateFieldInputs(command.fields());
        var current=index==null ? null : checkEditable(index,command);

        // Do not block task creation or other configuration changes during business database I/O.
        var checked=sqlAnalyzer.inspect(command);
        var basic=sourceIdentity(command.basic(),current,checked.analysis().sourceTable());
        var selected=checked.analysis().selectedFields(command.fields()==null ? List.of() : command.fields());
        var prepared=new ConfigurationCommand(basic,checked.sql(),selected);
        return cn.sunline.tss.compare.ControlPlaneLock.call(() -> {
            sqlAnalyzer.verifyConnections(checked);
            if (index==null) return createLocked(prepared,null);
            validate(prepared);
            checkEditable(index,prepared);
            repository.update(prepared);
            return finish(index);
        });
    }

    private ConfigurationSaveResult createLocked(ConfigurationCommand command,Long copySource) {
        validate(command);
        if(repository.find(command.basic().bcompIndex())!=null)throw ApiException.conflict("CONFIGURATION_ID_CONFLICT","核对配置编号已存在");
        repository.insert(command,copySource);return finish(command.basic().bcompIndex());
    }
    private static BasicConfiguration sourceIdentity(BasicConfiguration basic,ConfigurationDetail current,String source) {
        String declared=current==null ? null : current.basic().sourceTableName();
        if (blank(declared)) declared=basic.sourceTableName();
        if (blank(declared)) return basic.withSourceTable(source);
        String name=ConfigurationQuery.unquote(declared.substring(declared.lastIndexOf('.')+1).trim());
        if (!source.equalsIgnoreCase(name)) {
            // Older imports used the configuration code as a fallback, even for a suffixed code.
            if (current!=null && declared.equals(current.basic().name())) {
                String original=current.tableSql().origSql();
                if (!blank(original)) {
                    var previous=ConfigurationQuery.parse(original,true);
                    if (source.equalsIgnoreCase(ConfigurationQuery.unquote(previous.table().getName())))
                        return basic.withSourceTable(declared);
                }
            }
            throw ApiException.badRequest("SQL_SOURCE_TABLE_MISMATCH",
                "源 SQL 主表 "+source+" 与登记的真实表 "+declared+" 不一致，请检查 FROM 首表和配置标识");
        }
        return basic.withSourceTable(declared);
    }

    private ConfigurationDetail checkEditable(long index,ConfigurationCommand command) {
        var current=find(index);
        if(repository.inUse(index))throw ApiException.conflict("CONFIGURATION_IN_USE","核对配置正被等待或运行任务引用");
        if(!java.util.Objects.equals(current.basic().name(),command.basic().name()))throw ApiException.conflict("CONFIGURATION_CODE_IMMUTABLE","固定配置标识不可修改，请编辑配置名称或创建新配置");
        if(command.basic().sourceTableName()!=null && !blank(current.basic().sourceTableName()) && !java.util.Objects.equals(current.basic().sourceTableName(),command.basic().sourceTableName()))throw ApiException.conflict("CONFIGURATION_SOURCE_IMMUTABLE","真实来源表不可修改，请创建新配置");
        return current;
    }

    public ConfigurationSaveResult updateSampleLimit(long index,Integer limit) {
        if(limit!=null && (limit< -1 || limit>10000)) throw invalidSampleLimit();
        return cn.sunline.tss.compare.ControlPlaneLock.call(()->{
            find(index);
            if(repository.inUse(index))throw ApiException.conflict("CONFIGURATION_IN_USE","核对配置正被等待或运行任务引用");
            repository.updateSampleLimit(index,limit);
            return finish(index);
        });
    }

    static ApiException invalidSampleLimit() {
        return ApiException.badRequest("INVALID_SAMPLE_LIMIT","差异明细限制必须为 null、-1 或 0～10000 的整数");
    }

    public ConfigurationSaveResult copy(long index,CopyConfigurationRequest request){
        return cn.sunline.tss.compare.ControlPlaneLock.call(() -> copyLocked(index, request));
    }

    private ConfigurationSaveResult copyLocked(long index,CopyConfigurationRequest request) {
        var source=find(index);
        if(request==null||request.newIndex()<=0||blank(request.newName()))throw ApiException.badRequest("INVALID_COPY_REQUEST","新编号和名称不能为空");
        var b=source.basic();
        var command=new ConfigurationCommand(new BasicConfiguration(request.newIndex(),request.newName().trim(),b.module(),b.memo(),b.range(),b.timeNode(),b.state(),b.partitionNum(),b.dateMode(),b.maxPartitionNum(),b.sourceTableName(),b.configurationName(),b.configurationScope()),source.tableSql(),source.fields());
        return createLocked(command,index);
    }
    public ConfigurationOptions options(){return repository.options(fieldMatchByName);}

    public ConfigScriptImportResult importScript(MultipartFile file){
        return cn.sunline.tss.compare.ControlPlaneLock.call(() -> importScriptLocked(file));
    }

    private ConfigScriptImportResult importScriptLocked(MultipartFile file) {
        if(file==null||file.isEmpty())throw ApiException.badRequest("CONFIG_SCRIPT_REQUIRED","请选择或粘贴 Axon 配置脚本");
        if(file.getSize()>maxImportBytes)throw ApiException.payloadTooLarge("CONFIG_SCRIPT_TOO_LARGE","配置脚本超过允许的大小");
        ConfigurationRepository.ImportOutcome outcome;
        try(var reader=new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8)){
            outcome=repository.importScript(reader,scriptParser);
        }catch(IOException exception){throw ApiException.badRequest("CONFIG_SCRIPT_READ_FAILED","配置脚本读取失败");}
        boolean refreshed=true;
        try{cache.reload();}catch(RuntimeException exception){refreshed=false;}
        String storageWarning=repository.fullStorage().prepareAll();
        String warning=combineWarnings(refreshed?null:"配置已导入，但缓存刷新失败",storageWarning);
        var counts=outcome.counts();
        return new ConfigScriptImportResult(true,refreshed,counts.configurationCount(),counts.fieldCount(),counts.tableSqlCount(),warning,outcome.cleanup(),storageWarning);
    }

    private static String combineWarnings(String cache,String storage) {
        if(storage==null)return cache;
        return cache==null?"配置已保存；"+storage:cache+"；"+storage;
    }

    private ConfigurationSaveResult finish(long index){
        boolean refreshed=true;try{cache.reload();}catch(RuntimeException e){refreshed=false;}
        var config=find(index);
        String storageWarning=Integer.valueOf(-1).equals(config.basic().sampleLimit())?repository.fullStorage().prepare(index):null;
        String warning=combineWarnings(refreshed?null:"配置已保存，但缓存刷新失败",storageWarning);
        return new ConfigurationSaveResult(config,true,refreshed,warning,storageWarning);
    }
    private void validateBasic(ConfigurationCommand command){
        if(command==null||command.basic()==null||command.tableSql()==null)throw ApiException.badRequest("INVALID_CONFIGURATION","核对配置不完整");
        BasicConfiguration b=command.basic();TableSqlConfiguration s=command.tableSql();
        MaxPartitionNum.effective(b.maxPartitionNum());
        // Legacy Axon imports omit the date mode; keep the same optional rule as task/batch validation.
        if(b.bcompIndex()<=0||blank(b.name())||blank(b.state())||(!blank(b.dateMode())&&!("1".equals(b.dateMode())||"2".equals(b.dateMode())))||blank(s.origSql())||blank(s.destSql())||!repository.databasesExist(s.origDatabaseId(),s.destDatabaseId()))throw ApiException.badRequest("INVALID_CONFIGURATION","核对基本信息、SQL或数据库引用不完整");
        if(b.name().length()>100 || (b.sourceTableName()!=null && b.sourceTableName().length()>256) || (b.configurationName()!=null && b.configurationName().length()>200))throw ApiException.badRequest("INVALID_CONFIGURATION","配置标识、真实表名或配置名称超过允许长度");
    }

    private void validate(ConfigurationCommand command){
        validateBasic(command);
        if(command.fields()==null||command.fields().isEmpty())throw ApiException.badRequest("INVALID_CONFIGURATION","核对配置不完整");
        var s=command.tableSql();
        validateFieldInputs(command.fields());
        if(command.fields().stream().noneMatch(f -> "1".equals(f.indexFlag())))throw ApiException.badRequest("BUSINESS_KEY_REQUIRED","至少配置一个业务键字段");
        if (s.recordQuery() != null) {
            Set<String> keyNames = new HashSet<>();
            for (FieldRule field : command.fields()) {
                if ("1".equals(field.indexFlag()) && !keyNames.add(field.name()))
                    throw ApiException.badRequest("INVALID_RECORD_QUERY_MAPPING","配置物理回查时业务键字段名必须唯一");
            }
            if (!s.recordQuery().validFor(keyNames))
                throw ApiException.badRequest("INVALID_RECORD_QUERY_MAPPING","物理表回查映射必须使用合法标识符，并覆盖全部业务键字段");
        }
    }
    private void validateFieldInputs(List<FieldRule> fields) {
        Set<Long> oldIndexes=new HashSet<>(),newIndexes=new HashSet<>();
        Set<String> names=new HashSet<>();
        for(FieldRule f:fields){
            if(f==null||blank(f.name())||f.type()==null||!TYPES.contains(f.type()))throw ApiException.badRequest("INVALID_FIELD","字段名称或类型不合法");
            if(fieldMatchByName) {
                if(!names.add(f.name().trim().toLowerCase(Locale.ROOT)))throw ApiException.badRequest("DUPLICATE_FIELD_NAME","字段英文名必须唯一（不区分大小写）");
            } else {
                if(f.oldIndex()<=0||f.newIndex()<=0)throw ApiException.badRequest("INVALID_FIELD","两侧字段位置必须为正整数");
                if(!oldIndexes.add(f.oldIndex())||!newIndexes.add(f.newIndex()))throw ApiException.badRequest("DUPLICATE_FIELD_POSITION","两侧字段位置必须各自唯一");
            }
        }
    }

    private static boolean blank(String value){return value==null||value.isBlank();}
}
