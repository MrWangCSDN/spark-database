package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.Database;
import cn.sunline.tss.compare.api.ApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.sunline.tss.compare.configuration.ConfigurationSqlAnalysis.canonical;

/** Validate the saved rules, never replace them with the fields that a new save would infer. */
final class TssExportValidation {
    static final String INCOMPLETE = "INCOMPLETE_TSS_CONFIGURATION";

    record Issue(long bcompIndex, String comparisonCode, String sourceTableName, String configurationName,
                 String module, String reviserName, String reviserUsername, String code, String message) {}

    static final class Failed extends ApiException {
        final int total;
        final List<Issue> issues;

        Failed(int total, List<Issue> issues) {
            super(HttpStatus.UNPROCESSABLE_ENTITY, issues.stream().allMatch(i -> INCOMPLETE.equals(i.code()))
                    ? INCOMPLETE : "TSS_CONFIGURATION_VALIDATION_FAILED",
                "共校验 " + total + " 条配置，" + issues.size() + " 条未通过，未生成 SQL 文件");
            this.total = total;
            this.issues = List.copyOf(issues);
        }
    }

    static void check(ConfigurationCommand command, Map<Long,Database> databases, boolean matchByName,
                      ConfigurationSqlInspector inspector) {
        var basic = command.basic();
        var sql = command.tableSql();
        var missing = new ArrayList<String>();
        if (blank(basic.name())) missing.add("配置标识");
        if (blank(sql.origSql())) missing.add("源 SQL");
        if (blank(sql.destSql())) missing.add("目标 SQL");
        if (command.fields().isEmpty()) missing.add("字段规则");
        if (!missing.isEmpty()) throw ApiException.badRequest(INCOMPLETE, "请补全" + String.join("、",missing));
        ConfigurationRules.validateBasic(command);
        if (basic.sampleLimit() < -1 || basic.sampleLimit() > 10000) throw ConfigurationService.invalidSampleLimit();
        ConfigurationRules.validateFields(command, matchByName);
        if (!databases.containsKey(sql.origDatabaseId()))
            throw ApiException.badRequest("INVALID_CONFIGURATION", "源库连接不存在，请重新选择源库");
        if (!databases.containsKey(sql.destDatabaseId()))
            throw ApiException.badRequest("INVALID_CONFIGURATION", "目标库连接不存在，请重新选择目标库");

        var analysis = ConfigurationSqlAnalyzer.inspect(command, databases::get, inspector).analysis();
        ConfigurationRules.checkSavedSource(basic, analysis.sourceTable());
        // validateFields requires an explicit saved key, even if there is only one possible key.
        analysis.selectedFields(command.fields());
        checkStoredColumns(command.fields(), analysis.fields(), matchByName);
    }

    private static void checkStoredColumns(List<FieldRule> saved, List<FieldRule> actual, boolean matchByName) {
        var columns = new LinkedHashMap<String,FieldRule>();
        for (var field : actual) columns.put(canonical(field.name()), field);
        var extra = new LinkedHashSet<String>();
        for (var field : saved) {
            var result = columns.remove(canonical(field.name()));
            if (result == null) {
                extra.add(field.name());
            } else if (!matchByName && (result.oldIndex()!=field.oldIndex() || result.newIndex()!=field.newIndex())) {
                throw ApiException.badRequest("SQL_FIELD_RULES_MISMATCH", "字段 " + field.name()
                    + " 的位置与查询不一致，源端应为 " + result.oldIndex() + "，目标端应为 " + result.newIndex()
                    + "，请重新解析 SQL 后保存");
            }
        }
        if (!extra.isEmpty() || !columns.isEmpty()) {
            throw ApiException.badRequest("SQL_FIELD_RULES_MISMATCH", "字段规则与查询结果不一致"
                + names("，规则缺少 ",columns.keySet()) + names("，查询未返回 ",extra) + "，请重新解析 SQL 后保存");
        }
    }

    private static String names(String label, Set<String> names) {
        return names.isEmpty() ? "" : label + names.stream().limit(12).collect(Collectors.joining("、"));
    }

    private static boolean blank(String value) { return value==null || value.isBlank(); }
}
