package cn.sunline.tss.compare.result;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.*;
import java.util.*;

final class FullArchiveWorkbookWriter {
    byte[] write(FullArchiveRepository.ExportSnapshot data) {
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
            var summary=book.createSheet("统计");var s=data.summary();
            row(summary,"运行版本",s.runId());row(summary,"过滤版本",data.versionLabel());
            row(summary,"配置",s.configurationName());row(summary,"业务日期",s.resultDate());row(summary,"发布时间",s.publishedAt());
            row(summary,"原侧总量（核对时快照）",s.originCount());
            row(summary,"目标侧总量（核对时快照）",s.destinationCount());
            row(summary,"原始匹配量（核对时快照）",s.matchedCount());
            row(summary,"原始仅原侧",data.filter()==null?s.onlyOriginCount():data.filter().path("ORIGINAL_ONLY_ORIGIN_COUNT").asLong());
            row(summary,"原始仅目标侧",data.filter()==null?s.onlyDestinationCount():data.filter().path("ORIGINAL_ONLY_DESTINATION_COUNT").asLong());
            row(summary,"原始字段差异",data.filter()==null?s.differentCount():data.filter().path("ORIGINAL_DIFFERENT_COUNT").asLong());
            row(summary,"原始比对键重复",data.filter()==null?s.duplicateCount():data.filter().path("ORIGINAL_DUPLICATE_COUNT").asLong());
            row(summary,"原侧比对键重复（核对时快照）",s.duplicateOriginCount());
            row(summary,"目标侧比对键重复（核对时快照）",s.duplicateDestinationCount());
            if(data.filter()!=null){
                var names=List.of("剩余仅原侧","剩余仅目标侧","剩余字段差异","剩余比对键重复","规则命中记录","已排除记录");
                var keys=List.of("REMAINING_ONLY_ORIGIN_COUNT","REMAINING_ONLY_DESTINATION_COUNT","REMAINING_DIFFERENT_COUNT","REMAINING_DUPLICATE_COUNT","HIT_ROW_COUNT","EXCLUDED_ROW_COUNT");
                for(int i=0;i<keys.size();i++)row(summary,names.get(i),data.filter().path(keys.get(i)).asLong());
            }
            // The export includes an entry for every frozen rule, including those that matched zero records.
            boolean zeroRules=data.dedicated() && data.filter()!=null && data.hits().isEmpty();
            String basis=data.filter()==null?"历史原始统计":"所选规则剩余差异";
            long skipped=data.hits().stream().filter(rule->rule.invalidReason()!=null).count();
            if (skipped>0) {
                row(summary,"失效规则数",skipped);
                basis=skipped==data.hits().size()?"全部规则失效，已保留原始差异":basis+"（已跳过 "+skipped+" 条失效规则）";
            }
            row(summary,"统计口径",zeroRules?"专表原始差异（零规则）":basis);
            if(data.filter()!=null)row(summary,"规则修订",data.filter().path("revision").asText(data.versionLabel()));
            var fields=book.createSheet("字段统计");row(fields,"字段",data.filter()==null || zeroRules?"原始差异数量":"剩余差异数量");new TreeMap<>(data.fields()).forEach((f,c)->row(fields,f,c));
            var rules=book.createSheet("规则命中");row(rules,"规则名称","条件","动作","规则版本","命中记录","执行状态","失效原因");
            var wrapped=book.createCellStyle();
            wrapped.setWrapText(true);
            var longConditions=new LinkedHashMap<Integer,String>();
            for(var hit:data.hits()) {
                boolean invalid=hit.invalidReason()!=null;
                String sql=hit.conditionSql();
                boolean split=sql!=null && sql.length()>SpreadsheetVersion.EXCEL2007.getMaxTextLength();
                row(rules,hit.name(),split?"":sql,hit.action(),hit.version(),invalid?"—":hit.count(),
                    invalid?"规则失效":hit.count()==0?"未命中":"已命中");
                if (split) longConditions.put(rules.getLastRowNum(),sql);
                if (invalid) RuleReasonCells.write(rules.getRow(rules.getLastRowNum()),6,hit.invalidReason(),wrapped);
            }
            // A later rule can add more reason columns. Only then is the first free SQL column known.
            int continuation=rules.getRow(0).getLastCellNum();
            longConditions.forEach((index,sql)->RuleReasonCells.write(rules.getRow(index),1,continuation,sql,wrapped));
            for(var sheet:book){sheet.createFreezePane(0,1);for(int i=0;i<sheet.getRow(0).getLastCellNum();i++)sheet.setColumnWidth(i,i==1?14000:6500);}
            int last=rules.getRow(0).getLastCellNum()-1;
            for (int i=6;i<=last;i++)rules.setColumnWidth(i,70*256);
            rules.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(0,rules.getLastRowNum(),0,last));
            if (RuleWorkbookZip.needed(book)) {
                try (var zip=new RuleWorkbookZip(out)) { book.write(zip); }
            } else book.write(out);
            return out.toByteArray();
        }catch(IOException error){throw new IllegalStateException("生成全量差异过滤统计失败",error);}
    }
    private static void row(Sheet sheet,Object... values) {
        Row row=sheet.createRow(sheet.getPhysicalNumberOfRows());
        for(int i=0;i<values.length;i++){
            Cell cell=row.createCell(i);Object value=values[i];
            if(value instanceof Number number){long n=number.longValue();if(n>=-9_007_199_254_740_992L&&n<=9_007_199_254_740_992L)cell.setCellValue((double)n);else cell.setCellValue(Long.toString(n));}
            else cell.setCellValue(value==null?"":value.toString());
        }
    }
}
