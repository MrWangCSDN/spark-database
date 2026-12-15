package cn.sunline.tss.compare.result;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.*;
import org.apache.poi.xssf.usermodel.*;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTTable;
import org.springframework.stereotype.Component;

import java.io.*;

@Component
public class DailyResultWorkbookWriter {
    private static final long MAX_EXACT_EXCEL_INTEGER=9_007_199_254_740_992L;
    private static final String[] SUMMARY_FIXED={"领域"};
    private static final String[] DETAIL_FIXED={"领域","表","负责人"};
    private static final String[] FIELD_HEADERS={"领域","表","负责人","字段名称","差异数量","真实表名","配置名称","查询条件"};

    public byte[] write(DailyResultExportData data) {
        try(var workbook=new XSSFWorkbook();var output=new ByteArrayOutputStream()) {
            var styles=new Styles(workbook);
            writeSummary(workbook,data,styles);
            writeDetails(workbook,data,styles);
            writeFields(workbook,data,styles);
            if(!data.versions().isEmpty()) {
                var sheet=workbook.createSheet("统计口径");
                var row=sheet.createRow(0);
                int column=0;
                for(String title:java.util.List.of("配置编号","运行版本","统计口径","规则修订","过滤版本"))
                    text(row,column++,title,styles.header);
                for(var version:data.versions()) {
                    row=sheet.createRow(sheet.getLastRowNum()+1);
                    text(row,0,Long.toString(version.configuration()),styles.text);
                    text(row,1,version.run(),styles.text);text(row,2,version.mode(),styles.scope);
                    text(row,3,version.revision(),styles.text);text(row,4,version.filterId(),styles.text);
                }
                for(int i=0;i<5;i++)sheet.setColumnWidth(i,(i==3?67:i==1||i==4?40:24)*256);
                if (data.versions().stream().anyMatch(v->!v.invalidRules().isEmpty())) {
                    sheet.setColumnWidth(2,46*256);
                    writeInvalidRules(workbook,data,styles);
                }
            }
            workbook.write(output);
            return output.toByteArray();
        } catch(IOException error) {
            throw new IllegalStateException("生成每日核对结果工作簿失败",error);
        }
    }

    private static void writeInvalidRules(XSSFWorkbook book,DailyResultExportData data,Styles styles) {
        var sheet=book.createSheet("失效规则");
        var header=sheet.createRow(0);
        String[] names={"配置编号","表","配置名称","运行版本","过滤版本","规则名称","规则版本","失效原因"};
        int[] widths={16,30,32,40,40,30,14,70};
        for (int i=0;i<names.length;i++) {
            text(header,i,names[i],styles.header);
            sheet.setColumnWidth(i,widths[i]*256);
        }
        int index=0;
        for (var version:data.versions()) {
            for (var rule:version.invalidRules()) {
                var row=sheet.createRow(++index);
                text(row,0,Long.toString(version.configuration()),styles.text);
                text(row,1,version.tableName(),styles.text);
                text(row,2,version.configurationName(),styles.text);
                text(row,3,version.run(),styles.text);
                text(row,4,version.filterId(),styles.text);
                text(row,5,rule.name(),styles.scope);
                text(row,6,Long.toString(rule.version()),styles.text);
                RuleReasonCells.write(row,7,rule.reason(),styles.scope);
            }
        }
        sheet.createFreezePane(1,1);
        table(sheet,0,index,header.getLastCellNum()-1,"InvalidRules");
    }

    private static void writeSummary(XSSFWorkbook workbook,DailyResultExportData data,Styles styles) {
        var sheet=workbook.createSheet("领域汇总");
        int rowIndex=0,sectionNumber=0;
        for(var section:data.sections()) {
            int headerRow=rowIndex++;
            headers(sheet,headerRow,SUMMARY_FIXED,section.pair(),styles.header);
            duplicateHeaders(sheet.getRow(headerRow),6,styles.header);
            for(var item:section.domainRows()) {
                var row=sheet.createRow(rowIndex++);
                text(row,0,item.domain(),styles.text);
                duplicateCounts(row,6,item.duplicateOriginCount(),item.duplicateDestinationCount(),styles.number);
                numbers(row,1,item.originCount(),item.destinationCount(),item.onlyOriginCount(),item.onlyDestinationCount(),item.differentCount(),styles.number);
            }
            table(sheet,headerRow,rowIndex-1,8,"DomainSection"+(++sectionNumber));
            rowIndex++;
        }
        sheet.createFreezePane(0,1);
        widths(sheet,false);
    }

    private static void writeDetails(XSSFWorkbook workbook,DailyResultExportData data,Styles styles) {
        var sheet=workbook.createSheet("表明细");
        int rowIndex=0,sectionNumber=0;
        for(var section:data.sections()) {
            int headerRow=rowIndex++;
            headers(sheet,headerRow,DETAIL_FIXED,section.pair(),styles.header);
            var heading=sheet.getRow(headerRow);text(heading,8,"真实表名",styles.header);text(heading,9,"配置名称",styles.header);text(heading,10,"查询条件",styles.header);
            duplicateHeaders(heading,11,styles.header);
            for(var item:section.tableRows()) {
                var row=sheet.createRow(rowIndex++);
                text(row,0,item.domain(),styles.text);
                text(row,1,item.tableName(),styles.text);
                text(row,2,item.reviser(),styles.text);
                duplicateCounts(row,11,item.duplicateOriginCount(),item.duplicateDestinationCount(),styles.number);
                numbers(row,3,item.originCount(),item.destinationCount(),item.onlyOriginCount(),item.onlyDestinationCount(),item.differentCount(),styles.number);
                text(row,8,item.sourceTableName(),styles.text);text(row,9,item.configurationName(),styles.text);text(row,10,excelScope(item.configurationScope()),styles.scope);
            }
            table(sheet,headerRow,rowIndex-1,13,"TableSection"+(++sectionNumber));
            rowIndex++;
        }
        sheet.createFreezePane(0,1);
        widths(sheet,true);
    }

    private static void writeFields(XSSFWorkbook workbook,DailyResultExportData data,Styles styles) {
        var sheet=workbook.createSheet("表字段明细");
        var drawing=sheet.createDrawingPatriarch();
        var helper=workbook.getCreationHelper();
        boolean multiplePairs=data.sections().size()>1;
        int rowIndex=0,sectionNumber=0;
        for(var section:data.sections()) {
            if(multiplePairs) {
                var pair=section.pair();
                boolean sameNamedPair=data.sections().stream().filter(other->
                    other.pair().originDatabaseName().equalsIgnoreCase(pair.originDatabaseName()) &&
                    other.pair().destinationDatabaseName().equalsIgnoreCase(pair.destinationDatabaseName())).count()>1;
                String label=pair.originDatabaseName()+" → "+pair.destinationDatabaseName();
                if(sameNamedPair) label+="（数据库编号："+pair.originDatabaseId()+" → "+pair.destinationDatabaseId()+"）";
                title(sheet,rowIndex++,7,label,styles.title);
            }
            int headerRow=rowIndex++;
            var header=sheet.createRow(headerRow);
            for(int column=0;column<FIELD_HEADERS.length;column++) text(header,column,FIELD_HEADERS[column],styles.header);
            for(var item:section.fieldRows()) {
                var row=sheet.createRow(rowIndex++);
                text(row,0,item.domain(),styles.text);
                text(row,1,item.tableName(),styles.text);
                text(row,2,item.reviser(),styles.text);
                text(row,3,item.fieldName(),styles.text);
                number(row,4,item.differentCount(),styles.number);
                text(row,5,item.sourceTableName(),styles.text);text(row,6,item.configurationName(),styles.text);text(row,7,excelScope(item.configurationScope()),styles.scope);
                var anchor=helper.createClientAnchor();
                anchor.setCol1(1);anchor.setCol2(5);anchor.setRow1(row.getRowNum());anchor.setRow2(row.getRowNum()+2);
                var comment=drawing.createCellComment(anchor);
                comment.setAuthor("核对报表");
                comment.setString(helper.createRichTextString("配置编号："+item.bcompIndex()));
                row.getCell(1).setCellComment(comment);
            }
            table(sheet,headerRow,rowIndex-1,7,"FieldSection"+(++sectionNumber));
            rowIndex++;
        }
        sheet.createFreezePane(0,multiplePairs?2:1);
        sheet.setColumnWidth(0,22*256);
        sheet.setColumnWidth(1,30*256);
        sheet.setColumnWidth(2,28*256);
        sheet.setColumnWidth(3,32*256);
        sheet.setColumnWidth(4,20*256);sheet.setColumnWidth(5,30*256);sheet.setColumnWidth(6,30*256);sheet.setColumnWidth(7,60*256);
    }

    private static void title(XSSFSheet sheet,int rowIndex,int lastColumn,String label,CellStyle style) {
        var row=sheet.createRow(rowIndex);
        text(row,0,label,style);
        for(int column=1;column<=lastColumn;column++) row.createCell(column).setCellStyle(style);
        sheet.addMergedRegion(new CellRangeAddress(rowIndex,rowIndex,0,lastColumn));
    }

    private static void headers(XSSFSheet sheet,int rowIndex,String[] fixed,DailyResultExportData.DatabasePair pair,CellStyle style) {
        var row=sheet.createRow(rowIndex);int column=0;
        for(String value:fixed) text(row,column++,value,style);
        boolean duplicate=pair.originDatabaseName().equalsIgnoreCase(pair.destinationDatabaseName());
        String origin=(duplicate?"来源-":"")+pair.originDatabaseName();
        String destination=(duplicate?"目标-":"")+pair.destinationDatabaseName();
        text(row,column++,origin+"总量",style);
        text(row,column++,destination+"总量",style);
        text(row,column++,"仅"+origin+"存在",style);
        text(row,column++,"仅"+destination+"存在",style);
        text(row,column,"主键相同、字段不同",style);
    }

    private static void duplicateHeaders(Row row,int column,CellStyle style) {
        for(String title:java.util.List.of("比对键重复","原侧重复行数","目标侧重复行数"))text(row,column++,title,style);
    }
    private static void duplicateCounts(Row row,int column,long origin,long destination,CellStyle style) {
        number(row,column,Math.addExact(origin,destination),style);
        number(row,column+1,origin,style);
        number(row,column+2,destination,style);
    }

    private static String excelScope(String value) {
        if(value==null || value.length()<=32767) return value;
        String suffix="…（查询条件过长，已截断）";
        int length=32767-suffix.length();
        if(Character.isHighSurrogate(value.charAt(length-1))) length--;
        return value.substring(0,length)+suffix;
    }

    private static void text(Row row,int column,String value,CellStyle style) {
        var cell=row.createCell(column,CellType.STRING);
        cell.setCellValue(value);
        cell.setCellStyle(style);
    }

    private static void numbers(Row row,int start,long origin,long destination,long onlyOrigin,long onlyDestination,long different,CellStyle style) {
        long[] values={origin,destination,onlyOrigin,onlyDestination,different};
        for(int index=0;index<values.length;index++) {
            number(row,start+index,values[index],style);
        }
    }

    private static void number(Row row,int column,long value,CellStyle style) {
        if(value<-MAX_EXACT_EXCEL_INTEGER||value>MAX_EXACT_EXCEL_INTEGER)
            throw new IllegalArgumentException("报表数量超出Excel精确整数范围");
        var cell=row.createCell(column,CellType.NUMERIC);
        cell.setCellValue(value);
        cell.setCellStyle(style);
    }

    private static void table(XSSFSheet sheet,int headerRow,int lastDataRow,int lastColumn,String name) {
        if(lastDataRow<headerRow+1) return;
        var area=new AreaReference(new CellReference(headerRow,0),new CellReference(lastDataRow,lastColumn),SpreadsheetVersion.EXCEL2007);
        var table=sheet.createTable(area);
        table.setName(name);
        table.setDisplayName(name);
        table.setStyleName("TableStyleMedium2");
        CTTable definition=table.getCTTable();
        if(!definition.isSetAutoFilter()) definition.addNewAutoFilter();
        definition.getAutoFilter().setRef(area.formatAsString());
    }

    private static void widths(XSSFSheet sheet,boolean details) {
        sheet.setColumnWidth(0,22*256);
        int metricStart=1;
        if(details) {sheet.setColumnWidth(1,30*256);sheet.setColumnWidth(2,28*256);metricStart=3;}
        for(int column=metricStart;column<metricStart+4;column++) sheet.setColumnWidth(column,18*256);
        sheet.setColumnWidth(metricStart+4,24*256);
        int duplicates=details?11:6;
        for(int i=duplicates;i<duplicates+3;i++)sheet.setColumnWidth(i,20*256);
        if(details) {sheet.setColumnWidth(8,30*256);sheet.setColumnWidth(9,30*256);sheet.setColumnWidth(10,60*256);}
    }

    private static final class Styles {
        final CellStyle title,header,text,number,scope;
        Styles(XSSFWorkbook workbook) {
            var titleFont=workbook.createFont();titleFont.setBold(true);titleFont.setFontHeightInPoints((short)14);
            title=workbook.createCellStyle();title.setFont(titleFont);title.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());title.setFillPattern(FillPatternType.SOLID_FOREGROUND);title.setFont(white(workbook,titleFont));
            var headerFont=workbook.createFont();headerFont.setBold(true);headerFont.setColor(IndexedColors.WHITE.getIndex());
            header=workbook.createCellStyle();header.setFont(headerFont);header.setFillForegroundColor(IndexedColors.BLUE_GREY.getIndex());header.setFillPattern(FillPatternType.SOLID_FOREGROUND);header.setWrapText(true);
            text=workbook.createCellStyle();
            scope=workbook.createCellStyle();scope.setWrapText(true);
            number=workbook.createCellStyle();number.setDataFormat(workbook.createDataFormat().getFormat("#,##0"));
        }
        private static Font white(XSSFWorkbook workbook,Font source) {
            var font=workbook.createFont();font.setBold(source.getBold());font.setFontHeightInPoints(source.getFontHeightInPoints());font.setColor(IndexedColors.WHITE.getIndex());return font;
        }
    }
}
