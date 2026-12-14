package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Only field rules and candidate keys cross the HTTP boundary, never credentials or plan output. */
public record ConfigurationSqlAnalysis(String sourceTable, String targetTable, List<FieldRule> fields,
                                       List<KeyOption> keyOptions) {
    public record KeyOption(String type, String name, List<String> columns) {
        Set<String> columnSet() {
            return columns.stream().map(ConfigurationSqlAnalysis::canonical).collect(Collectors.toSet());
        }
    }

    static String canonical(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    List<FieldRule> selectedFields(List<FieldRule> requested) {
        var keys = new HashSet<String>();
        for (var field : requested) {
            if ("1".equals(field.indexFlag())) keys.add(canonical(field.name()));
        }
        if (keys.isEmpty()) {
            if (keyOptions.size() == 1) return fields;
            throw new ChoiceRequired(this);
        }
        if (keyOptions.stream().noneMatch(option -> option.columnSet().equals(keys))) {
            var missing = new TreeSet<>(keys);
            fields.forEach(field -> missing.remove(canonical(field.name())));
            String hint = missing.isEmpty() ? "" : "查询结果缺少 "+String.join("、",missing)+"。";
            throw ApiException.badRequest("INVALID_BUSINESS_KEY",
                hint+"业务键必须完整匹配一组主键或唯一索引，键列须在两侧保留原名。请重新解析 SQL 并选择");
        }
        return withKeys(fields, keys);
    }

    static List<FieldRule> withKeys(List<FieldRule> fields, Set<String> keys) {
        return fields.stream().map(f -> new FieldRule(f.name(),f.type(),f.memo(),f.oldIndex(),f.newIndex(),
            keys.contains(canonical(f.name())) ? "1" : "0", f.enumFlag(),f.enumIndex(),"0",f.ignoreValue(),f.ignoreFlag())).toList();
    }

    static final class ChoiceRequired extends ApiException {
        final ConfigurationSqlAnalysis analysis;
        ChoiceRequired(ConfigurationSqlAnalysis analysis) {
            super(org.springframework.http.HttpStatus.BAD_REQUEST,"BUSINESS_KEY_SELECTION_REQUIRED",
                "查询字段覆盖多组主键或唯一索引，请选择一组业务键后保存");
            this.analysis = analysis;
        }
    }
}
