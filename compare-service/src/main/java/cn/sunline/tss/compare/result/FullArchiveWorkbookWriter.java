package cn.sunline.tss.compare.result;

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
            row(summary,"原侧总量",s.originCount());row(summary,"目标侧总量",s.destinationCount());row(summary,"原始仅原侧",s.onlyOriginCount());row(summary,"原始仅目标侧",s.onlyDestinationCount());row(summary,"原始字段差异",s.differentCount());
            if(data.filter()!=null){
                var names=List.of("剩余仅原侧","剩余仅目标侧","剩余字段差异","规则命中记录","已排除记录");
                var keys=List.of("REMAINING_ONLY_ORIGIN_COUNT","REMAINING_ONLY_DESTINATION_COUNT","REMAINING_DIFFERENT_COUNT","HIT_ROW_COUNT","EXCLUDED_ROW_COUNT");
                for(int i=0;i<keys.size();i++)row(summary,names.get(i),data.filter().path(keys.get(i)).asLong());
            }
            var fields=book.createSheet("字段统计");row(fields,"字段","剩余差异数量");new TreeMap<>(data.fields()).forEach((f,c)->row(fields,f,c));
            var rules=book.createSheet("规则命中");row(rules,"规则名称","条件","动作","规则版本","命中记录");
            for(var hit:data.hits())row(rules,hit.get("name"),hit.get("conditionSql"),hit.get("action"),hit.get("version"),hit.get("count"));
            for(var sheet:book){sheet.createFreezePane(0,1);for(int i=0;i<sheet.getRow(0).getLastCellNum();i++)sheet.setColumnWidth(i,i==1?14000:6500);}
            book.write(out);return out.toByteArray();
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
