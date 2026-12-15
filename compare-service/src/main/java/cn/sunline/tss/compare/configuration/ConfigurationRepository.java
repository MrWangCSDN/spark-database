package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.PageResult;
import cn.sunline.tss.compare.metadata.MetadataSqlDialect;
import cn.sunline.tss.compare.result.FullArchiveCleanup;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Locale;
import java.io.Reader;
import java.time.Clock;
import java.util.Objects;

@Repository
public class ConfigurationRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASIC_COLUMNS="BCOMP_INDEX,BCOMP_NAME,BCOMP_MODULE,BCOMP_MEMO,BCOMP_RANGE,BCOMP_TIME_NODE,"
        +"BCOMP_STATE,BCOMP_PARTITION_NUM,BCOMP_DATE_MODE,BCOMP_MAX_PARTITION_NUM,SOURCE_TABLE_NAME,CONFIGURATION_NAME,"
        +"CONFIGURATION_SCOPE,BCOMP_SAMPLE_LIMIT";
    private static final RowMapper<BasicConfiguration> BASIC_MAPPER=(rs,n)->{
        int sampleLimit=rs.getInt(14);
        Integer storedLimit=rs.wasNull()?null:sampleLimit;
        return new BasicConfiguration(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
            rs.getString(6),rs.getString(7),(Integer)rs.getObject(8),rs.getString(9),MaxPartitionNum.fromMetadata(rs.getObject(10)),
            rs.getString(11),rs.getString(12),rs.getString(13),storedLimit);
    };
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MetadataSqlDialect dialect;
    private final Clock clock;
    private final ConfigurationFullSampleStorage fullStorage;
    ConfigurationFullSampleStorage fullStorage(){return fullStorage;}
    public ConfigurationRepository(DataSource source,@Value("${compare.jdbc-query-timeout-seconds:30}")int timeout){
        this(source, timeout, MetadataSqlDialect.forType(cn.sunline.tss.compare.metadata.MetadataDbType.GAUSSDB));
    }
    @Autowired
    public ConfigurationRepository(DataSource source,@Value("${compare.jdbc-query-timeout-seconds:30}")int timeout, MetadataSqlDialect dialect){
        this(source,timeout,dialect,Clock.systemDefaultZone());
    }
    ConfigurationRepository(DataSource source,int timeout,MetadataSqlDialect dialect,Clock clock){
        jdbc=new JdbcTemplate(source);jdbc.setQueryTimeout(timeout);transaction=new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.dialect=dialect;
        this.fullStorage=new ConfigurationFullSampleStorage(source);
        this.clock=Objects.requireNonNull(clock,"clock");
    }

    ConfigurationDetail find(long index){
        List<BasicConfiguration> basics=jdbc.query("SELECT "+BASIC_COLUMNS+" FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'",
            BASIC_MAPPER,index);
        if(basics.isEmpty())return null;
        // A missing SQL row is itself an export issue. Allow the editor to repair it via normal validated save.
        record SqlRow(TableSqlConfiguration sql, boolean invalidMapping) {}
        var row=jdbc.queryForObject("""
            SELECT s.ORIG_DATABASE_ID,s.DEST_DATABASE_ID,s.ORIG_SQL,s.DEST_SQL,s.RECORD_QUERY_CONFIG
            FROM TSS_BCOMP_CONF_NEW c LEFT JOIN TSS_BCOMP_TABLE_SQL_NEW s ON s.BCOMP_INDEX=c.BCOMP_INDEX
            WHERE c.BCOMP_INDEX=? AND c.BCOMP_TYPE='2'
            """,(rs,n)->{
                var mapping=readMapping(rs.getString(5));
                var sql=new TableSqlConfiguration(rs.getLong(1),rs.getLong(2),Objects.toString(rs.getString(3),""),
                    Objects.toString(rs.getString(4),""),mapping.value());
                return new SqlRow(sql,mapping.invalid());
            },index);
        List<FieldRule> fields=jdbc.query("SELECT FIELD_NAME,FIELD_TYPE,FIELD_MEMO,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_ENUM_FLAG,FIELD_ENUM_INDEX,FIELD_PARTITION_FLAG,FIELD_IGNORE_VALUE,FIELD_IGNORE_FLAG FROM TSS_BCOMP_FIELD_NEW WHERE BCOMP_INDEX=? ORDER BY FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_NAME",
            (rs,n)->new FieldRule(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),rs.getString(6),rs.getString(7),(Long)rs.getObject(8),rs.getString(9),rs.getString(10),rs.getString(11)),index);
        return new ConfigurationDetail(basics.get(0),row.sql(),fields,row.invalidMapping());
    }

    PageResult<BasicConfiguration> list(int page,int size){return list(page,size,null);}
    PageResult<BasicConfiguration> list(int page,int size,String keyword){return list(page,size,keyword,false);}
    PageResult<BasicConfiguration> list(int page,int size,String keyword,boolean fullOnly){
        String where=" WHERE BCOMP_TYPE='2'";
        if(fullOnly)where+=" AND BCOMP_SAMPLE_LIMIT=-1";
        var parameters=new ArrayList<Object>();
        if(keyword!=null&&!keyword.isBlank()){
            where+=" AND (LOWER(BCOMP_NAME) LIKE ? ESCAPE '!' OR LOWER(COALESCE(SOURCE_TABLE_NAME,'')) LIKE ? ESCAPE '!' OR LOWER(COALESCE(CONFIGURATION_NAME,'')) LIKE ? ESCAPE '!')";
            String filter="%"+keyword.toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%";
            parameters.add(filter);parameters.add(filter);parameters.add(filter);
        }
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_CONF_NEW"+where,Long.class,parameters.toArray());
        var pageSql=dialect.page("SELECT "+BASIC_COLUMNS+" FROM TSS_BCOMP_CONF_NEW"+where+" ORDER BY BCOMP_INDEX",(long)page*size,size);
        parameters.addAll(pageSql.parameters());
        List<BasicConfiguration> items=jdbc.query(pageSql.sql(),BASIC_MAPPER,parameters.toArray());
        return new PageResult<>(items,page,size,total==null?0:total);
    }

    boolean inUse(long index){Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=? AND TASK_STATE IN ('1','2')",Integer.class,index);return count!=null&&count>0;}
    boolean databasesExist(long oldId,long newId){Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID IN (?,?)",Integer.class,oldId,newId);return count!=null&&count==(oldId==newId?1:2);}
    Database database(long id) {
        var rows=jdbc.query("""
            SELECT DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION,DATABASE_GENERATERKEY
            FROM TSS_BCOMP_DATABASE_CONFIG_NEW WHERE DATABASE_ID=?
            """, (rs,n) -> readDatabase(rs),id);
        if(rows.isEmpty()) throw cn.sunline.tss.compare.api.ApiException.badRequest("INVALID_CONFIGURATION","数据库连接不存在");
        return rows.get(0);
    }

    static Database readDatabase(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Database(rs.getString("DATABASE_URL"),rs.getString("DATABASE_USER"),
            rs.getString("DATABASE_PASSWORD"),rs.getString("DATABASE_DRIVER"),
            rs.getString("DATABASE_ENCRYPTION"),rs.getString("DATABASE_GENERATERKEY"));
    }

    void updateSampleLimit(long index,Integer limit) {
        transaction.executeWithoutResult(tx->{
            jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2' FOR UPDATE",Long.class,index);
            if(!Integer.valueOf(-1).equals(limit) && jdbc.queryForObject(
                    "SELECT COUNT(*) FROM TSS_BCOMP_FILTER_BIND_NEW WHERE BCOMP_INDEX=?",Long.class,index)>0)
                throw boundMode();
            jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=? WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'",limit,index);
        });
    }

    private static cn.sunline.tss.compare.api.ApiException boundMode() {
        return cn.sunline.tss.compare.api.ApiException.conflict("CONFIGURATION_HAS_IGNORE_RULES","请先解除该配置绑定的全部忽略规则，再修改全量保存方式");
    }

    record ImportOutcome(AxonConfigScriptParser.ParseResult counts,ResultCleanupSummary cleanup) {}

    ImportOutcome importScript(Reader reader,AxonConfigScriptParser parser){
        try {
            return transaction.execute(status->{
                Integer active=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW WHERE TASK_STATE IN ('1','2')",Integer.class);
                if(active!=null&&active>0)throw cn.sunline.tss.compare.api.ApiException.conflict("CONFIG_IMPORT_TASKS_ACTIVE","存在等待或运行任务，不能替换核对配置");
                var identities=new StableConfigurationIds(jdbc);identities.bootstrap();
                var metadata=new HashMap<Long,String[]>();
                jdbc.query("SELECT BCOMP_INDEX,SOURCE_TABLE_NAME,CONFIGURATION_NAME,CONFIGURATION_SCOPE FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_TYPE='2'",
                    (org.springframework.jdbc.core.RowCallbackHandler)rs->metadata.put(rs.getLong(1),new String[]{rs.getString(2),rs.getString(3),rs.getString(4)}));
                var limits=new HashMap<Long,Integer>();
                var sampleLimits=new HashMap<Long,Integer>();
                jdbc.query("SELECT BCOMP_INDEX,BCOMP_MAX_PARTITION_NUM,BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_TYPE='2' ORDER BY BCOMP_INDEX FOR UPDATE",rs->{
                    long index=rs.getLong(1);
                    limits.put(index,MaxPartitionNum.fromMetadata(rs.getObject(2)));
                    int sampleLimit=rs.getInt(3);
                    if(!rs.wasNull()) sampleLimits.put(index,sampleLimit);
                });
                var parsed=parser.parse(reader,command->{
                    if(command.kind()==AxonConfigScriptParser.Kind.CLEAR)jdbc.update("DELETE FROM "+command.value());
                    else jdbc.update(command.value(),command.parameters().toArray());
                },identities::resolve);
                Long configurations=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_CONF_NEW",Long.class);
                Long fields=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FIELD_NEW",Long.class);
                Long sqls=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TABLE_SQL_NEW",Long.class);
                if(configurations==null||fields==null||sqls==null||configurations!=parsed.configurationCount()||fields!=parsed.fieldCount()||sqls!=parsed.tableSqlCount()||configurations.longValue()!=sqls.longValue())
                    throw cn.sunline.tss.compare.api.ApiException.badRequest("INVALID_CONFIG_SCRIPT","配置脚本三表数据数量不一致");
                Integer missingDatabases=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_TABLE_SQL_NEW s LEFT JOIN TSS_BCOMP_DATABASE_CONFIG_NEW o ON o.DATABASE_ID=s.ORIG_DATABASE_ID LEFT JOIN TSS_BCOMP_DATABASE_CONFIG_NEW d ON d.DATABASE_ID=s.DEST_DATABASE_ID WHERE o.DATABASE_ID IS NULL OR d.DATABASE_ID IS NULL",Integer.class);
                if(missingDatabases!=null&&missingDatabases>0)throw cn.sunline.tss.compare.api.ApiException.badRequest("INVALID_CONFIG_SCRIPT","配置脚本引用的数据库连接不存在");
                {
                    Integer missingKeys=jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_CONF_NEW c WHERE c.BCOMP_TYPE='2' AND NOT EXISTS (SELECT 1 FROM TSS_BCOMP_FIELD_NEW f WHERE f.BCOMP_INDEX=c.BCOMP_INDEX AND f.FIELD_INDEX_FLAG='1')",Integer.class);
                    if(missingKeys!=null&&missingKeys>0)throw cn.sunline.tss.compare.api.ApiException.badRequest("INVALID_CONFIG_SCRIPT","主键哈希分区必须配置业务键字段");
                }
                jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_PARTITION_NUM=1 WHERE BCOMP_PARTITION_NUM IS NULL");
                jdbc.update("UPDATE TSS_BCOMP_FIELD_NEW SET FIELD_PARTITION_FLAG='0'");
                var legacyLimits=limits.entrySet().stream()
                    .filter(entry->!parsed.explicitMaxPartitionIndexes().contains(entry.getKey()))
                    .map(entry->new Object[]{entry.getValue(),entry.getKey()}).toList();
                if(!legacyLimits.isEmpty()) jdbc.batchUpdate("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_MAX_PARTITION_NUM=? WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'",legacyLimits);
                // Explicit script values are validated as non-null integers. NULL identifies an omitted limit.
                if(!sampleLimits.isEmpty()) {
                    var savedLimits=sampleLimits.entrySet().stream().map(entry->new Object[]{entry.getValue(),entry.getKey()}).toList();
                    jdbc.batchUpdate("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=? WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2' AND BCOMP_SAMPLE_LIMIT IS NULL",savedLimits);
                }
                // Compare restored modes with the previously locked type-2 rows. Removed IDs have no new configuration.
                var boundOutsideFull=jdbc.queryForList("""
                    SELECT c.BCOMP_INDEX FROM TSS_BCOMP_CONF_NEW c
                    WHERE (c.BCOMP_TYPE IS NULL OR c.BCOMP_TYPE<>'2' OR c.BCOMP_SAMPLE_LIMIT IS NULL OR c.BCOMP_SAMPLE_LIMIT<>-1)
                    AND EXISTS (SELECT 1 FROM TSS_BCOMP_FILTER_BIND_NEW b WHERE b.BCOMP_INDEX=c.BCOMP_INDEX)
                    """,Long.class);
                if(boundOutsideFull.stream().anyMatch(index->Integer.valueOf(-1).equals(sampleLimits.get(index)))) throw boundMode();
                for(var entry:metadata.entrySet()) jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET SOURCE_TABLE_NAME=COALESCE(SOURCE_TABLE_NAME,?),CONFIGURATION_NAME=COALESCE(CONFIGURATION_NAME,?),CONFIGURATION_SCOPE=COALESCE(CONFIGURATION_SCOPE,?) WHERE BCOMP_INDEX=?",entry.getValue()[0],entry.getValue()[1],entry.getValue()[2],entry.getKey());
                jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET SOURCE_TABLE_NAME=COALESCE(SOURCE_TABLE_NAME,BCOMP_NAME),CONFIGURATION_NAME=COALESCE(CONFIGURATION_NAME,BCOMP_NAME)");
                Clock committedAt=Clock.fixed(clock.instant(),clock.getZone());
                String cutoff=FullArchiveCleanup.cutoff(committedAt);
                return new ImportOutcome(parsed,ResultHistoryCleanup.clean(jdbc,cutoff,cutoff));
            });
        } catch(cn.sunline.tss.compare.api.ApiException exception){throw exception;}
        catch(DataAccessException exception){throw cn.sunline.tss.compare.api.ApiException.unprocessable("CONFIG_SCRIPT_EXECUTION_FAILED","配置导入或历史结果清理失败，均未提交，请检查数据库表结构、约束或执行日志",exception);}
    }

    void insert(ConfigurationCommand command,Long copySource) {
        transaction.executeWithoutResult(status->{
            var identities=new StableConfigurationIds(jdbc);identities.bootstrap();identities.register(command.basic().bcompIndex(),command.basic().name());
            insertBasic(command.basic());
            if(copySource!=null) {
                Integer limit=jdbc.queryForObject("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=?",Integer.class,copySource);
                jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_SAMPLE_LIMIT=? WHERE BCOMP_INDEX=?",limit,command.basic().bcompIndex());
            }
            insertSql(command.basic().bcompIndex(),command.tableSql());
            insertFields(command.basic().bcompIndex(),command.fields());
        });
    }
    void update(ConfigurationCommand command){transaction.executeWithoutResult(status->{
        BasicConfiguration b=command.basic();
        jdbc.update("UPDATE TSS_BCOMP_CONF_NEW SET BCOMP_NAME=?,BCOMP_MODULE=?,BCOMP_MEMO=?,BCOMP_RANGE=?,BCOMP_TIME_NODE=?,BCOMP_STATE=?,BCOMP_PARTITION_NUM=?,BCOMP_DATE_MODE=?,BCOMP_MAX_PARTITION_NUM=COALESCE(?,BCOMP_MAX_PARTITION_NUM,64),SOURCE_TABLE_NAME=COALESCE(?,SOURCE_TABLE_NAME),CONFIGURATION_NAME=COALESCE(?,CONFIGURATION_NAME),CONFIGURATION_SCOPE=COALESCE(?,CONFIGURATION_SCOPE) WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'",b.name(),b.module(),b.memo(),b.range(),b.timeNode(),b.state(),1,b.dateMode(),b.maxPartitionNum(),b.sourceTableName(),b.configurationName(),b.configurationScope(),b.bcompIndex());
        jdbc.update("DELETE FROM TSS_BCOMP_TABLE_SQL_NEW WHERE BCOMP_INDEX=?",b.bcompIndex());insertSql(b.bcompIndex(),command.tableSql());
        jdbc.update("DELETE FROM TSS_BCOMP_FIELD_NEW WHERE BCOMP_INDEX=?",b.bcompIndex());insertFields(b.bcompIndex(),command.fields());
    });}

    private void insertBasic(BasicConfiguration b){jdbc.update("INSERT INTO TSS_BCOMP_CONF_NEW(BCOMP_INDEX,BCOMP_NAME,BCOMP_TYPE,BCOMP_MODULE,BCOMP_MEMO,BCOMP_RANGE,BCOMP_TIME_NODE,BCOMP_STATE,BCOMP_PARTITION_NUM,BCOMP_DATE_MODE,BCOMP_MAX_PARTITION_NUM,SOURCE_TABLE_NAME,CONFIGURATION_NAME,CONFIGURATION_SCOPE) VALUES(?,?,'2',?,?,?,?,?,?,?,?,?,?,?)",b.bcompIndex(),b.name(),b.module(),b.memo(),b.range(),b.timeNode(),b.state(),1,b.dateMode(),MaxPartitionNum.effective(b.maxPartitionNum()),b.sourceTableName()==null?b.name():b.sourceTableName(),b.configurationName()==null?b.name():b.configurationName(),b.configurationScope());}
    private void insertSql(long index,TableSqlConfiguration sql) {
        jdbc.update("INSERT INTO TSS_BCOMP_TABLE_SQL_NEW(BCOMP_INDEX,ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL,RECORD_QUERY_CONFIG) VALUES(?,?,?,?,?,?)",
            index,sql.origDatabaseId(),sql.destDatabaseId(),sql.origSql(),sql.destSql(),writeMapping(sql.recordQuery()));
    }

    record SavedMapping(RecordQueryMapping value, boolean invalid) {}

    static SavedMapping readMapping(String value) {
        if (value==null) return new SavedMapping(null,false);
        try {
            var mapping=JSON.readerFor(RecordQueryMapping.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .<RecordQueryMapping>readValue(value);
            if (mapping!=null && (incomplete(mapping.origin()) || incomplete(mapping.destination())))
                return new SavedMapping(null,true);
            return new SavedMapping(mapping,false);
        } catch (JsonProcessingException error) {
            return new SavedMapping(null,true);
        }
    }

    private static boolean incomplete(RecordQueryMapping.Lookup lookup) {
        return lookup!=null && (lookup.table()==null || lookup.keys()==null || lookup.keys().values().stream().anyMatch(Objects::isNull));
    }

    private static String writeMapping(RecordQueryMapping mapping) {
        if (mapping == null || (mapping.origin() == null && mapping.destination() == null)) return null;
        try { return JSON.writeValueAsString(mapping); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("物理表回查映射无法编码",error); }
    }
    private void insertFields(long index,List<FieldRule> fields){for(FieldRule f:fields)jdbc.update("INSERT INTO TSS_BCOMP_FIELD_NEW(BCOMP_INDEX,FIELD_NAME,FIELD_TYPE,FIELD_MEMO,FIELD_OLD_INDEX,FIELD_NEW_INDEX,FIELD_INDEX_FLAG,FIELD_ENUM_FLAG,FIELD_ENUM_INDEX,FIELD_PARTITION_FLAG,FIELD_IGNORE_VALUE,FIELD_IGNORE_FLAG) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",index,f.name(),f.type(),f.memo(),f.oldIndex(),f.newIndex(),f.indexFlag(),f.enumFlag(),f.enumIndex(),"0",f.ignoreValue(),f.ignoreFlag());}

    ConfigurationOptions options(){
        return options(false);
    }
    ConfigurationOptions options(boolean fieldMatchByName){
        List<String> states=jdbc.query("SELECT DISTINCT BCOMP_STATE FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_STATE IS NOT NULL ORDER BY BCOMP_STATE",(rs,n)->rs.getString(1));
        List<ConfigurationOptions.EnumOption> enums=jdbc.query("SELECT CONV_ENUM_INDEX,ORIG_ENUM_VALUE,DEST_ENUM_VALUE FROM TSS_BCOMP_ENUM_NEW ORDER BY CONV_ENUM_INDEX,ORIG_ENUM_VALUE",(rs,n)->new ConfigurationOptions.EnumOption(rs.getLong(1),rs.getString(2),rs.getString(3)));
        List<ConfigurationOptions.IgnoreOption> ignores=jdbc.query("SELECT IGNORE_ID,IGNORE_VALUE FROM TSS_IGNORE_VALUE_NEW ORDER BY IGNORE_ID,IGNORE_VALUE",(rs,n)->new ConfigurationOptions.IgnoreOption(rs.getLong(1),rs.getString(2)));
        return new ConfigurationOptions(states,enums,ignores,fieldMatchByName);
    }
}
