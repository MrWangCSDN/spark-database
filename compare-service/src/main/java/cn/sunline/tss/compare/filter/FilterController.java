package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.PageResult;
import cn.sunline.tss.compare.api.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class FilterController {
    private final DifferenceRules rules;
    private final SavedFilters filters;
    FilterController(DifferenceRules rules,SavedFilters filters) { this.rules=rules; this.filters=filters; }

    @ExceptionHandler({HttpMessageNotReadableException.class,MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ApiError invalidParameters(HttpServletRequest request) {
        String code=request.getRequestURI().contains("/difference-rules") ? "INVALID_FILTER_RULE" : "INVALID_FILTER_REQUEST";
        return new ApiError(code,"过滤请求参数格式无效",UUID.randomUUID().toString().replace("-","").substring(0,16));
    }

    @PostMapping("/difference-rules/validate")
    DifferenceRules.Validation validate(@RequestBody DifferenceRules.Draft draft) { return rules.validate(draft); }
    @PostMapping("/difference-rules")
    @ResponseStatus(HttpStatus.CREATED)
    FilterRule create(@RequestBody DifferenceRules.Draft draft) { return rules.save(null,draft); }
    @PutMapping("/difference-rules/{ruleId}")
    FilterRule update(@PathVariable String ruleId,@RequestBody DifferenceRules.Draft draft) { return rules.save(ruleId,draft); }
    @DeleteMapping("/difference-rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String ruleId,@RequestParam(required=false) Long version) { rules.delete(ruleId,version); }
    @GetMapping("/difference-rules/{ruleId}")
    FilterRule get(@PathVariable String ruleId) { return rules.get(ruleId); }
    @GetMapping("/difference-rules")
    PageResult<?> rules(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,
                        @RequestParam(required=false) Long configurationId,@RequestParam(defaultValue="false") boolean checkLatest) {
        return checkLatest ? rules.checkedList(page,size,configurationId) : rules.list(page,size,configurationId);
    }

    @PostMapping("/full-archives/{runId}/filters")
    @ResponseStatus(HttpStatus.CREATED)
    FilterSummary apply(@PathVariable String runId,@RequestBody SavedFilters.Apply apply) { return filters.apply(runId,apply); }
    @GetMapping("/full-archives/{runId}/filters")
    PageResult<FilterSummary> versions(@PathVariable String runId,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        return filters.list(runId,page,size);
    }
    @GetMapping("/full-archives/{runId}/filters/latest")
    FilterSummary latest(@PathVariable String runId) { return filters.latest(runId); }
    @GetMapping("/difference-filter-runs/{filterId}")
    FilterSummary version(@PathVariable String filterId) { return filters.get(filterId); }
    @PostMapping("/difference-filter-runs/batch")
    SavedFilters.BatchResult batch(@RequestBody SavedFilters.Batch input) { return filters.batch(input); }
}
