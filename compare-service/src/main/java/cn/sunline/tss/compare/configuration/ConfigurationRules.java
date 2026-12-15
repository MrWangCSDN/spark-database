package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

/** Shared by manual saves and read-only validation of the saved export snapshot. */
final class ConfigurationRules {
    private static final Set<String> TYPES = Set.of("1","2","3","4");

    private ConfigurationRules() {}

    static void validateBasic(ConfigurationCommand command) {
        if (command==null || command.basic()==null || command.tableSql()==null)
            throw ApiException.badRequest("INVALID_CONFIGURATION","核对配置不完整");
        var basic=command.basic();
        var sql=command.tableSql();
        MaxPartitionNum.effective(basic.maxPartitionNum());
        // Legacy Axon imports omit the date mode.
        if (basic.bcompIndex()<=0 || blank(basic.name()) || blank(basic.state())
                || (!blank(basic.dateMode()) && !"1".equals(basic.dateMode()) && !"2".equals(basic.dateMode()))
                || blank(sql.origSql()) || blank(sql.destSql()))
            throw ApiException.badRequest("INVALID_CONFIGURATION","核对基本信息、SQL或数据库引用不完整");
        if (basic.name().length()>100 || (basic.sourceTableName()!=null && basic.sourceTableName().length()>256)
                || (basic.configurationName()!=null && basic.configurationName().length()>200))
            throw ApiException.badRequest("INVALID_CONFIGURATION","配置标识、真实表名或配置名称超过允许长度");
    }

    static void validateFields(ConfigurationCommand command, boolean fieldMatchByName) {
        var fields=command.fields();
        if (fields==null || fields.isEmpty()) throw ApiException.badRequest("INVALID_CONFIGURATION","核对配置不完整");
        validateFieldInputs(fields,fieldMatchByName);
        var keys=new HashSet<String>();
        var mapping=command.tableSql().recordQuery();
        for (var field : fields) {
            if (!"1".equals(field.indexFlag())) continue;
            if (!keys.add(field.name()) && mapping!=null)
                throw ApiException.badRequest("INVALID_RECORD_QUERY_MAPPING","配置物理回查时业务键字段名必须唯一");
        }
        if (keys.isEmpty()) throw ApiException.badRequest("BUSINESS_KEY_REQUIRED","至少配置一个业务键字段");
        if (mapping!=null && !mapping.validFor(keys))
            throw ApiException.badRequest("INVALID_RECORD_QUERY_MAPPING","物理表回查映射必须使用合法标识符，并覆盖全部业务键字段");
    }

    static void validateFieldInputs(List<FieldRule> fields, boolean fieldMatchByName) {
        Set<Long> oldIndexes=new HashSet<>(),newIndexes=new HashSet<>();
        Set<String> names=new HashSet<>();
        for (FieldRule f:fields) {
            if (f==null || blank(f.name()) || f.type()==null || !TYPES.contains(f.type()))
                throw ApiException.badRequest("INVALID_FIELD","字段名称或类型不合法");
            if (fieldMatchByName) {
                if (!names.add(canonical(f.name())))
                    throw ApiException.badRequest("DUPLICATE_FIELD_NAME","字段英文名必须唯一（不区分大小写）");
            } else {
                if (f.oldIndex()<=0 || f.newIndex()<=0)
                    throw ApiException.badRequest("INVALID_FIELD","两侧字段位置必须为正整数");
                if (!oldIndexes.add(f.oldIndex()) || !newIndexes.add(f.newIndex()))
                    throw ApiException.badRequest("DUPLICATE_FIELD_POSITION","两侧字段位置必须各自唯一");
            }
        }
    }

    static BasicConfiguration sourceIdentity(BasicConfiguration basic,ConfigurationDetail current,String source) {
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
                    if (source.equalsIgnoreCase(previous.mainTableName()))
                        return basic.withSourceTable(declared);
                }
            }
            throw ApiException.badRequest("SQL_SOURCE_TABLE_MISMATCH",
                "源 SQL 主表 "+source+" 与登记的真实表 "+declared+" 不一致，请检查 FROM 首表和配置标识");
        }
        return basic.withSourceTable(declared);
    }

    static void checkSavedSource(BasicConfiguration basic, String source) {
        // On export the SQL cannot serve as its own proof of the historical source.
        // A legacy defaulted code such as acct_1 can still identify a query against acct.
        String declared=basic.sourceTableName();
        if (declared!=null && declared.equals(basic.name()) && declared.regionMatches(true,0,source+"_",0,source.length()+1)
                && declared.substring(source.length()+1).matches("[0-9]+")) return;
        sourceIdentity(basic,null,source);
    }

    private static boolean blank(String value) { return value==null || value.isBlank(); }
}
