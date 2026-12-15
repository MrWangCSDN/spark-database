package cn.sunline.tss.compare.result;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;

/** Keep one row per rule, even when hundreds of missing targets exceed Excel's text limit. */
final class RuleReasonCells {
    private RuleReasonCells() {}

    static void write(Row row,int first,String reason,CellStyle style) {
        var sheet=row.getSheet();
        var header=sheet.getRow(0);
        int limit=SpreadsheetVersion.EXCEL2007.getMaxTextLength();
        for(int start=0,column=first;start<reason.length();column++) {
            if(header.getCell(column)==null) {
                var title=header.createCell(column);
                title.setCellValue("失效原因（续 "+(column-first)+"）");
                title.setCellStyle(header.getCell(first).getCellStyle());
                sheet.setColumnWidth(column,sheet.getColumnWidth(first));
            }
            int end=Math.min(start+limit,reason.length());
            if(end<reason.length() && Character.isHighSurrogate(reason.charAt(end-1)))end--;
            var cell=row.createCell(column);
            cell.setCellValue(reason.substring(start,end));
            cell.setCellStyle(style);
            start=end;
        }
    }
}
