package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/results")
public class DailyResultController {
    private static final Logger log = LoggerFactory.getLogger(DailyResultController.class);
    private final DailyResultRepository repository;
    private final DailyResultExportService exportService;
    public DailyResultController(DailyResultRepository repository) {
        this(repository,new DailyResultExportService(repository,new DailyResultWorkbookWriter()));
    }
    @Autowired
    public DailyResultController(DailyResultRepository repository,DailyResultExportService exportService) {
        this.repository=repository;this.exportService=exportService;
    }
    @GetMapping
    DailyResultRepository.Results list(@RequestParam String date,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) String domain,@RequestParam(required=false) String configurationName,@RequestParam(required=false) String reviser,
            @RequestParam(defaultValue="false") boolean summaryOnly) {
        validate(date,page,size);return repository.list(date,page,size,domain,configurationName,reviser,summaryOnly);
    }
    @GetMapping("/export")
    ResponseEntity<org.springframework.core.io.Resource> export(@RequestParam(required=false) String date,@RequestParam(defaultValue="current") String mode,
            @RequestParam(defaultValue="false") boolean includeDuplicateSamples) {
        validate(date,0,20);
        if(!java.util.Set.of("current","original").contains(mode))throw ApiException.badRequest("INVALID_EXPORT_MODE","统计口径必须为 current 或 original");
        var body=exportService.export(date,"original".equals(mode),includeDuplicateSamples);
        String encoded=URLEncoder.encode("每日核对结果-"+date+".xlsx",StandardCharsets.UTF_8).replace("+","%20");
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"daily-results-"+date+".xlsx\"; filename*=UTF-8''"+encoded)
            .body(body);
    }
    @GetMapping("/{index}/{date}")
    DailyResultSummary exact(@PathVariable long index,@PathVariable String date,@RequestParam(defaultValue="false") boolean summaryOnly) {
        validate(date,0,20);return repository.exact(index,date,summaryOnly);
    }
    @GetMapping("/{index}/{date}/field-patterns")
    java.util.List<DailyResultRepository.FieldPatternResult> fieldPatterns(@PathVariable long index,@PathVariable String date,@RequestParam String version,@RequestParam(required=false) String filterId) {
        validate(date,0,20);
        long started = System.nanoTime();
        try {
            return repository.fieldPatterns(index,date,version,filterId);
        } finally {
            logSlowRead(started,"field-patterns",index,date,0,false);
        }
    }
    @GetMapping("/{index}/{date}/differences")
    DailyResultRepository.Samples samples(@PathVariable long index,@PathVariable String date,@RequestParam String type,@RequestParam String version,@RequestParam(required=false) String patternId,@RequestParam(required=false) String filterId,
                                        @RequestParam(defaultValue="0") long page,@RequestParam(defaultValue="20") int size,@RequestParam(required=false) Long afterDiffNo) {
        validate(date,page,size);
        if(afterDiffNo!=null && afterDiffNo<0)throw ApiException.badRequest("INVALID_PAGE","样本分页游标不能为负数");
        if(!java.util.Set.of("2","3","4","5").contains(type)) throw ApiException.badRequest("INVALID_DIFFERENCE_TYPE","请选择有效差异类型");
        if(patternId!=null&&(!"4".equals(type)||!patternId.matches("[a-f0-9]{64}"))) throw ApiException.badRequest("INVALID_PATTERN","字段组合编号不合法");
        long started = System.nanoTime();
        try {
            return repository.samples(index,date,type,version,patternId,page,size,filterId,afterDiffNo);
        } finally {
            logSlowRead(started,"differences",index,date,page,afterDiffNo!=null);
        }
    }

    private static void logSlowRead(long started,String endpoint,long index,String date,long page,boolean cursor) {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
        if (elapsed >= 1000) {
            log.info("resultBrowseSlow endpoint={} index={} date={} page={} cursor={} elapsedMs={}",
                endpoint,index,date,page,cursor,elapsed);
        }
    }
    @GetMapping("/{index}/{date}/duplicate-keys")
    DuplicateKeys.Groups duplicateGroups(@PathVariable long index,@PathVariable String date,@RequestParam String version,
        @RequestParam(required=false)String filterId,@RequestParam(defaultValue="0")long page,@RequestParam(defaultValue="20")int size) {
        validate(date,page,size);return repository.duplicateGroups(index,date,version,filterId,page,size);
    }
    @GetMapping("/{index}/{date}/duplicate-keys/{keyRef}")
    DuplicateKeys.Detail duplicateDetail(@PathVariable long index,@PathVariable String date,@PathVariable long keyRef,
        @RequestParam String version,@RequestParam(required=false)String filterId,@RequestParam(defaultValue="0")long originPage,
        @RequestParam(defaultValue="0")long destinationPage,@RequestParam(defaultValue="20")int size) {
        validate(date,originPage,size);validate(date,destinationPage,size);
        return repository.duplicateDetail(index,date,version,filterId,keyRef,originPage,destinationPage,size);
    }

    static void validate(String date,long page,int size) {
        try { if(!date.matches("[0-9]{8}")) throw new IllegalArgumentException();LocalDate.parse(date,DateTimeFormatter.BASIC_ISO_DATE); }
        catch(RuntimeException e) { throw ApiException.badRequest("INVALID_DATE","核对日期必须是有效的8位日期"); }
        if(page<0||size<1||size>100||page>Long.MAX_VALUE/size) throw ApiException.badRequest("INVALID_PAGE","分页参数不合法");
    }
}
