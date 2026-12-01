package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.*;
import cn.sunline.tss.compare.storage.FullSampleStorageStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/full-archives")
public class FullArchiveController {
    private final FullArchiveRepository repository;
    private final RecordQueryService queries;
    private final RecordQueryController parser;
    FullArchiveController(FullArchiveRepository repository,RecordQueryService queries,ObjectMapper json) {
        this.repository=repository;this.queries=queries;parser=new RecordQueryController(queries,json);
    }
    @GetMapping PageResult<DailyResultSummary> list(@RequestParam(defaultValue="0")int page,@RequestParam(defaultValue="20")int size,
        @RequestParam(required=false)Long configurationId,@RequestParam(required=false)String date) {
        if(date!=null)DailyResultController.validate(date,page,size);else page(page,size);
        if(configurationId!=null&&configurationId<1)throw invalid();return repository.list(page,size,configurationId,date);
    }
    @GetMapping("/{runId}") DailyResultSummary exact(@PathVariable String runId) {id(runId);return repository.exact(runId);}
    @GetMapping("/{runId}/current") cn.sunline.tss.compare.filter.CurrentDifferenceView current(@PathVariable String runId,@RequestParam(defaultValue="false")boolean original) {
        id(runId);return repository.current(runId,original);
    }
    @GetMapping("/{runId}/storage") FullSampleStorageStatus storage(@PathVariable String runId) {id(runId);return repository.storage(runId);}
    @GetMapping("/{runId}/differences") DailyResultRepository.Samples differences(@PathVariable String runId,@RequestParam String type,
        @RequestParam(required=false)String filterId,@RequestParam(defaultValue="remaining")String view,@RequestParam(required=false)String patternId,
        @RequestParam(defaultValue="0")long page,@RequestParam(defaultValue="20")int size) {
        id(runId);page(page,size);view(view);if(filterId!=null)id(filterId);
        if(!Set.of("2","3","4").contains(type))throw invalid();
        if(patternId!=null&&(!"4".equals(type)||!patternId.matches("[a-f0-9]{64}")))throw invalid();
        if(filterId==null&&!"remaining".equals(view))throw invalid();
        return repository.samples(runId,type,repository.effectiveFilter(runId,filterId,false),view,patternId,page,size);
    }
    @GetMapping("/{runId}/field-patterns") List<DailyResultRepository.FieldPatternResult> patterns(@PathVariable String runId,
        @RequestParam(required=false)String filterId,@RequestParam(defaultValue="remaining")String view) {
        id(runId);if(filterId!=null)id(filterId);view(view);return repository.patterns(runId,repository.effectiveFilter(runId,filterId,false),view);
    }
    @GetMapping("/{runId}/query-context") RecordQueryService.Context context(@PathVariable String runId,@RequestParam String version) {
        identity(runId,version);return queries.archiveContext(runId);
    }
    @PostMapping(value="/{runId}/record-query",consumes=MediaType.APPLICATION_JSON_VALUE)
    RecordQueryResponse query(@PathVariable String runId,HttpServletRequest request) {
        var input=parser.readRequest(request);identity(runId,input.version());return queries.archiveQuery(runId,input);
    }
    @GetMapping("/{runId}/filter-export") ResponseEntity<byte[]> export(@PathVariable String runId,@RequestParam(required=false)String filterId,@RequestParam(defaultValue="false")boolean original) {
        id(runId);if(filterId!=null)id(filterId);
        var snapshot=repository.export(runId,repository.effectiveFilter(runId,filterId,original));
        var body=new FullArchiveWorkbookWriter().write(snapshot);
        String fileName="full-archive-"+filePart(snapshot.summary().runId())+"-"+filePart(snapshot.versionLabel())+".xlsx";
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+fileName+"\"").body(body);
    }
    private static String filePart(String id){return id.replaceAll("[^A-Za-z0-9-]","_");}
    private static void identity(String runId,String version){id(runId);if(!runId.equals(version))throw invalid();}
    private static void id(String id){if(id==null||id.isBlank()||id.length()>36)throw invalid();}
    private static void page(long page,int size){if(page<0||size<1||size>100||page>Long.MAX_VALUE/size)throw invalid();}
    private static void view(String view){if(!Set.of("remaining","excluded","all").contains(view))throw invalid();}
    private static ApiException invalid(){return ApiException.badRequest("INVALID_ARCHIVE_REQUEST","存档查询参数不合法");}
}
