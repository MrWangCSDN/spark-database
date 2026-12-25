package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.core.io.*;
import java.io.*;
import java.nio.file.*;
import java.util.function.Consumer;

/** The supplementary sheet is ordered by the complete canonical key. Each value belongs to one physical member. */
final class DuplicateKeyWorkbook {
    private final SXSSFWorkbook book;
    private Sheet sheet;
    private int sheetNo,nextRow;
    private String previousKey,previousRun;

    private DuplicateKeyWorkbook(SXSSFWorkbook book) {this.book=book;}

    static Resource append(byte[] template,Consumer<DuplicateKeyWorkbook> writeRows) {
        Path path=null;
        try {
            path=Files.createTempFile("bd-duplicate-",".xlsx");
            try(var base=new XSSFWorkbook(new ByteArrayInputStream(template));
                var workbook=new SXSSFWorkbook(base,32,true,false) {
                    @Override protected ZipArchiveOutputStream createArchiveOutputStream(OutputStream out) {
                        // SXSSF repacks the template, including its shared strings.
                        if (!RuleWorkbookZip.needed(base)) return super.createArchiveOutputStream(out);
                        var zip=new RuleWorkbookZip(out);
                        zip.setUseZip64(zip64Mode);
                        return zip;
                    }
                };
                var out=Files.newOutputStream(path)) {
                var rows=new DuplicateKeyWorkbook(workbook);
                writeRows.accept(rows);
                rows.finishSheet();
                workbook.write(out);
            }
            // The HTTP resource converter closes the stream, including on client disconnect.
            return new InputStreamResource(Files.newInputStream(path,StandardOpenOption.READ,StandardOpenOption.DELETE_ON_CLOSE));
        } catch(IOException e) {
            throw ApiException.internal("RESULT_EXPORT_FAILED","生成比对键重复明细工作簿失败",e);
        } finally {
            if(path!=null)try {Files.deleteIfExists(path);}catch(IOException ignored) { /* DELETE_ON_CLOSE owns the open file. */ }
        }
    }

    void member(DailyResultSummary header,DailyResultRepository.Sample sample) {
        JsonNode detail=sample.detail();
        boolean origin="origin".equals(detail.path("duplicateSide").asText());
        if(!origin && !"destination".equals(detail.path("duplicateSide").asText()))
            throw ApiException.unprocessable("DUPLICATE_GROUP_INVALID","重复键样本缺少侧别",null);
        if(!header.runId().equals(previousRun) || !sample.businessKey().equals(previousKey)) {
            previousRun=header.runId();previousKey=sample.businessKey();
            for(JsonNode key:detail.path("keys")) {
                var row=row(header,sample,"键字段");
                text(row,8,key.path("name").asText());text(row,9,key.path("label").asText());
                text(row,12,key.path("value").asText());
            }
        }
        for(JsonNode field:detail.path("fields")) {
            var row=row(header,sample,"样本字段");
            integer(row,6,sample.sampleNo());text(row,7,origin?"原侧":"目标侧");
            text(row,8,field.path("name").asText());text(row,9,field.path("label").asText());
            var value=field.get(origin?"originValue":"destinationValue");
            if(value==null || value.isNull())text(row,13,"SQL NULL");
            else {text(row,origin?10:11,value.asText());text(row,13,"有值");}
            if(detail.path("truncated").asBoolean())text(row,14,"已裁剪");
        }
    }

    private Row row(DailyResultSummary header,DailyResultRepository.Sample sample,String kind) {
        if(sheet==null || nextRow==SpreadsheetVersion.EXCEL2007.getMaxRows()) {
            finishSheet();
            sheet=book.createSheet(++sheetNo==1?"比对键重复":"比对键重复-"+sheetNo);
            sheet.createFreezePane(0,1);nextRow=0;
            var headings=sheet.createRow(nextRow++);int i=0;
            for(String title:new String[]{"配置编号","配置名称","完整比对键","原侧原始行数","目标侧原始行数","记录类别","样本序号","侧别","字段名","字段说明","原侧样本值","目标侧样本值","键值","值状态","样本裁剪","保存口径"}) {
                sheet.setColumnWidth(i,((i==2||i==10||i==11)?36:20)*256);text(headings,i++,title);
            }
        }
        var row=sheet.createRow(nextRow++);
        integer(row,0,header.bcompIndex());text(row,1,header.configurationName());text(row,2,sample.businessKey());
        integer(row,3,sample.detail().path("duplicateOriginCount").asLong());
        integer(row,4,sample.detail().path("duplicateDestinationCount").asLong());text(row,5,kind);
        text(row,15,header.detailLimit()==-1?"全量归档":"有限取样");
        return row;
    }
    private void finishSheet() {
        if(sheet!=null)sheet.setAutoFilter(new CellRangeAddress(0,nextRow-1,0,15));
    }
    private static void text(Row row,int column,String text) {row.createCell(column,CellType.STRING).setCellValue(text);}
    private static void integer(Row row,int column,long value) {
        if(value<=9_007_199_254_740_992L)row.createCell(column).setCellValue((double)value);
        else text(row,column,Long.toString(value));
    }
}
