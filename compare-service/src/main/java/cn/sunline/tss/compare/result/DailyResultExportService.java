package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import org.slf4j.Logger;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class DailyResultExportService {
    private static final Logger log=LoggerFactory.getLogger(DailyResultExportService.class);
    private final DailyResultRepository repository;
    private final DailyResultWorkbookWriter writer;

    public DailyResultExportService(DailyResultRepository repository,DailyResultWorkbookWriter writer) {
        this.repository=repository;this.writer=writer;
    }

    public byte[] export(String date) {return export(date,false);}
    public byte[] export(String date,boolean original) {
        try {
            return export(date,original,false).getContentAsByteArray();
        } catch(java.io.IOException error) {
            throw ApiException.internal("RESULT_EXPORT_FAILED","读取每日核对结果工作簿失败",error);
        }
    }
    public Resource export(String date,boolean original,boolean includeDuplicateSamples) {
        try {
            var snapshot=repository.exportSnapshot(date,original);
            if(snapshot.results().isEmpty()) throw ApiException.notFound("RESULT_NOT_FOUND","该日期没有可导出的核对结果");
            var summary=writer.write(DailyResultExportProjection.build(snapshot,original));
            if(!includeDuplicateSamples || snapshot.results().stream().noneMatch(row->sampleCount(row.summary())>0))return new ByteArrayResource(summary);
            return DuplicateKeyWorkbook.append(summary,book->{
                for(var row:snapshot.results()) {
                    var header=row.summary();long expected=sampleCount(header);
                    if(expected>0)repository.writeDuplicates(header,header.current()==null?null:header.current().summary().filterId(),expected,book);
                }
            });
        } catch(ApiException error) {
            log.warn("Daily result export rejected: date={}, code={}, causeType={}",date,error.code(),
                error.getCause()==null?error.getClass().getSimpleName():error.getCause().getClass().getSimpleName());
            throw error;
        } catch(RuntimeException error) {
            log.warn("Daily result export failed: date={}, causeType={}",date,error.getClass().getSimpleName());
            throw ApiException.internal("RESULT_EXPORT_FAILED","生成每日核对结果报表失败",error);
        }
    }
    private static long sampleCount(DailyResultSummary header) {
        return header.current()==null ? header.duplicateSamples() : header.current().summary().remainingDuplicateCount();
    }
}
