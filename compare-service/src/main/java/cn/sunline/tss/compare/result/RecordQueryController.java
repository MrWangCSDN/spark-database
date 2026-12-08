package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.api.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

@RestController
@RequestMapping("/api/results/{index}/{date}")
final class RecordQueryController {
    private static final int MAX_BODY_BYTES = 4096;
    private static final Set<String> MEMBERS = Set.of("version","type","sampleNo","allFields","queryAllColumns","filterId");
    private static final Set<String> TYPES = Set.of("2","3","4");
    private final RecordQueryService service;
    private final ObjectMapper json;

    RecordQueryController(RecordQueryService service,ObjectMapper json) {
        this.service=service;
        this.json=json;
    }

    @GetMapping("/query-context")
    RecordQueryService.Context context(@PathVariable long index,@PathVariable String date,
                                       @RequestParam(required=false) String version) {
        DailyResultController.validate(date,0,20);
        validateIdentity(index,version);
        return service.context(index,date,version);
    }

    @PostMapping(value="/record-query",consumes=MediaType.APPLICATION_JSON_VALUE)
    RecordQueryResponse query(@PathVariable long index,@PathVariable String date,HttpServletRequest request) {
        DailyResultController.validate(date,0,20);
        var input=readRequest(request);
        validateIdentity(index,input.version());
        return service.query(index,date,input);
    }

    RecordQueryService.Request readRequest(HttpServletRequest request) {
        try {
            byte[] bytes=request.getInputStream().readNBytes(MAX_BODY_BYTES+1);
            if (bytes.length>MAX_BODY_BYTES) throw invalid();
            var root=RecordQuerySnapshot.read(json,new String(bytes,StandardCharsets.UTF_8));
            if (root==null || !root.isObject()) throw invalid();
            var members=root.fieldNames();
            while (members.hasNext()) {
                if (!MEMBERS.contains(members.next())) throw invalid();
            }
            String version=RecordQuerySnapshot.requiredText(root,"version");
            String type=RecordQuerySnapshot.requiredText(root,"type");
            var number=root.path("sampleNo");
            var all=root.path("allFields");
            var queryAll=root.path("queryAllColumns");
            if (!TYPES.contains(type) || !number.isIntegralNumber() || !number.canConvertToLong()
                || number.longValue()<=0 || (!all.isMissingNode() && !all.isBoolean())
                || (!queryAll.isMissingNode() && !queryAll.isBoolean())) throw invalid();
            if (all.booleanValue() && queryAll.booleanValue())
                throw ApiException.badRequest("INVALID_RECORD_QUERY","核对 SQL 全部字段与主表物理字段只能选择一种");
            var scope=ReadOnlyRecordQuery.FieldScope.SUMMARY;
            if (all.booleanValue()) scope=ReadOnlyRecordQuery.FieldScope.PHYSICAL;
            if (queryAll.booleanValue()) scope=ReadOnlyRecordQuery.FieldScope.QUERY;
            String filter=root.has("filterId") ? RecordQuerySnapshot.requiredText(root,"filterId") : null;
            if(filter!=null && (filter.isBlank() || filter.length()>36))throw invalid();
            return new RecordQueryService.Request(version,type,number.longValue(),scope,filter);
        } catch (IOException | IllegalArgumentException error) {
            throw invalid();
        }
    }

    private static void validateIdentity(long index,String version) {
        if (index<=0 || version==null || version.isBlank() || version.length()>128) throw invalid();
    }

    private static ApiException invalid() {
        return ApiException.badRequest("INVALID_RECORD_QUERY","回查参数必须包含结果版本、差异类型和有效样本编号");
    }
}
