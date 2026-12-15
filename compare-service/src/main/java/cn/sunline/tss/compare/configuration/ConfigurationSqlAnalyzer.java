package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.KeyOption;
import cn.sunline.tss.compare.configuration.ConfigurationSqlInspector.Column;
import cn.sunline.tss.compare.configuration.ConfigurationSqlInspector.Side;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.stream.Collectors;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

final class ConfigurationSqlAnalyzer {
    private final ConfigurationRepository repository;

    ConfigurationSqlAnalyzer(ConfigurationRepository repository) {
        this.repository = repository;
    }

    record Checked(ConfigurationSqlAnalysis analysis, TableSqlConfiguration sql, Database origin, Database target) {}

    Checked inspect(ConfigurationCommand command) {
        try (var inspector=new ConfigurationSqlInspector()) {
            return inspect(command,repository::database,inspector);
        }
    }

    static Checked inspect(ConfigurationCommand command, LongFunction<Database> databases,
                           ConfigurationSqlInspector inspector) {
        if (command==null || command.tableSql()==null)
            throw ApiException.badRequest("INVALID_CONFIGURATION","请填写两侧数据库和 SQL");
        var sql = command.tableSql();
        if (sql.origDatabaseId()<=0 || sql.destDatabaseId()<=0 || sql.origSql()==null || sql.origSql().isBlank()
                || sql.destSql()==null || sql.destSql().isBlank())
            throw ApiException.badRequest("INVALID_CONFIGURATION","请填写两侧数据库和 SQL");
        var previous = existingFields(command.fields());
        var sourceQuery = ConfigurationQuery.parse(sql.origSql(),true);
        var targetQuery = ConfigurationQuery.parse(sql.destSql(),false);
        String sourceTable = sourceQuery.mainTableName();
        String targetTable = targetQuery.mainTableName();
        if (!sourceTable.equalsIgnoreCase(targetTable)) throw differentTables(sourceTable,targetTable);
        var origin = databases.apply(sql.origDatabaseId());
        var target = databases.apply(sql.destDatabaseId());
        var source = inspector.check(origin,sourceQuery,true);
        var destination = inspector.check(target,targetQuery,false);
        if (!source.sameMainTable(destination)) throw differentTables(source.resolvedTable(),destination.resolvedTable());
        if (!source.columns().keySet().equals(destination.columns().keySet())) {
            throw ApiException.badRequest("SQL_FIELDS_MISMATCH","源 SQL 和目标 SQL 查询字段不一致，请核对结果列名或 AS 别名。源端独有 "
                +difference(source,destination)+"，目标端独有 "+difference(destination,source));
        }

        var fields = new ArrayList<FieldRule>();
        var labels = new HashMap<String,String>();
        for (var entry : source.columns().entrySet()) {
            String name = entry.getKey();
            var column = entry.getValue();
            var destColumn = destination.columns().get(name);
            if (column.label().length()>100 || !column.label().matches("[A-Za-z_][A-Za-z0-9_$]*"))
                throw ApiException.badRequest("INVALID_FIELD","字段英文名必须是 100 字符以内的英文标识符，请检查 "+column.label());
            var field = rule(column,destColumn,previous.get(name));
            fields.add(field);
            labels.put(name,field.name());
        }
        // Both result sets already have the same canonical labels, including any AS aliases.
        var options = candidates(sourceTable,source.keys(),labels);
        var result = options.size()==1 ? ConfigurationSqlAnalysis.withKeys(fields,options.get(0).columnSet()) : List.copyOf(fields);
        var analysis = new ConfigurationSqlAnalysis(sourceTable,targetTable,result,options);
        var stored = new TableSqlConfiguration(sql.origDatabaseId(),sql.destDatabaseId(),sourceQuery.stored(),
            targetQuery.stored(),sql.recordQuery());
        return new Checked(analysis,stored,origin,target);
    }

    private static ApiException differentTables(String sourceTable, String targetTable) {
        return ApiException.badRequest("SQL_MAIN_TABLE_MISMATCH",
            "源 SQL 和目标 SQL 主表不一致。源端主表 "+sourceTable+"，目标端主表 "+targetTable+"。请检查两侧 FROM 首表。");
    }

    void verifyConnections(Checked checked) {
        if (!checked.origin().equals(repository.database(checked.sql().origDatabaseId()))
                || !checked.target().equals(repository.database(checked.sql().destDatabaseId()))) {
            throw ApiException.conflict("CONFIGURATION_DATABASE_CHANGED","校验期间数据库连接已变更，请重新保存");
        }
    }

    private static Map<String,FieldRule> existingFields(List<FieldRule> fields) {
        var byName = new HashMap<String,FieldRule>();
        if (fields==null) return byName;
        for (var field : fields) {
            if (field==null || field.name()==null || field.name().isBlank())
                throw ApiException.badRequest("INVALID_FIELD","字段名称不合法");
            if (byName.putIfAbsent(canonical(field.name()),field)!=null)
                throw ApiException.badRequest("DUPLICATE_FIELD_NAME","字段英文名必须唯一（不区分大小写）");
        }
        return byName;
    }

    private static String difference(Side left, Side right) {
        return left.columns().entrySet().stream().filter(e -> !right.columns().containsKey(e.getKey()))
            .map(e -> e.getValue().label()).limit(12).collect(Collectors.joining(", ","[","]"));
    }

    private static FieldRule rule(Column source, Column target, FieldRule previous) {
        // FIELD_TYPE is a Spark comparison mode, not a JDBC type. Match new Axon fields.
        if (previous==null) return new FieldRule(source.label(),"1",source.label(),source.position(),
            target.position(),"0","0",null,"0",null,"0");
        return new FieldRule(previous.name().trim(),previous.type(),previous.memo(),source.position(),target.position(),
            "0",previous.enumFlag(),previous.enumIndex(),"0",previous.ignoreValue(),previous.ignoreFlag());
    }

    private static List<KeyOption> candidates(String table, List<KeyOption> indexes, Map<String,String> labels) {
        var result = new ArrayList<KeyOption>();
        var hints = new ArrayList<String>();
        var seen = new HashSet<Set<String>>();
        for (var key : indexes) {
            var columns = key.columnSet();
            // Many drivers also report the primary key's backing index as a unique index.
            if (columns.size()!=key.columns().size() || !seen.add(columns)) continue;
            var missing = key.columns().stream().filter(name -> !labels.containsKey(canonical(name))).toList();
            if (missing.isEmpty()) {
                result.add(new KeyOption(key.type(),key.name(),key.columns().stream()
                    .map(name -> labels.get(canonical(name))).toList()));
            } else if (hints.size()<3) {
                String type = "PRIMARY_KEY".equals(key.type()) ? "主键" : "唯一索引 "+key.name()+" ";
                hints.add(type+"缺少 "+String.join("、",missing));
            }
        }
        if (result.isEmpty()) {
            String hint = hints.isEmpty() ? "" : "。"+String.join("，",hints);
            throw ApiException.badRequest("SQL_KEY_NOT_COVERED",
                "查询字段中没有覆盖主键或者唯一索引所有字段，请检查两侧最终结果列名或 AS 别名是否覆盖主表 "+table+" 的一组完整键列"+hint);
        }
        return List.copyOf(result);
    }
}
