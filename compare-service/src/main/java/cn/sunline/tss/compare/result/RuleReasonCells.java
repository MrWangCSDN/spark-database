package cn.sunline.tss.compare.result;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;

/** Split long rule text across columns, keeping one row per rule. */
final class RuleReasonCells {
    private RuleReasonCells() {}

    static void write(Row row,int first,String reason,CellStyle style) {
        write(row,first,first+1,reason,style);
    }

    static void write(Row row,int first,int continuation,String text,CellStyle style) {
        var sheet=row.getSheet();
        var header=sheet.getRow(0);
        int limit=SpreadsheetVersion.EXCEL2007.getMaxTextLength();
        for(int start=0,part=0;start<text.length();part++) {
            int column=part==0?first:continuation+part-1;
            if(header.getCell(column)==null) {
                var title=header.createCell(column);
                title.setCellValue(header.getCell(first).getStringCellValue()+"（续 "+part+"）");
                title.setCellStyle(header.getCell(first).getCellStyle());
                sheet.setColumnWidth(column,sheet.getColumnWidth(first));
            }
            int end=Math.min(start+limit,text.length());
            if(end<text.length() && Character.isHighSurrogate(text.charAt(end-1)))end--;
            var cell=row.getCell(column,Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
            cell.setCellValue(text.substring(start,end));
            cell.setCellStyle(style);
            start=end;
        }
    }
}
