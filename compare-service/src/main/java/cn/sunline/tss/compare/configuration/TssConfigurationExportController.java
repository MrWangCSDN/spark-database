package cn.sunline.tss.compare.configuration;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
class TssConfigurationExportController {
    private final TssConfigurationExporter exporter;

    TssConfigurationExportController(TssConfigurationExporter exporter) {
        this.exporter = exporter;
    }

    record ValidationError(String code, String message, String traceId, int total, List<TssExportValidation.Issue> issues) {}

    @ExceptionHandler(TssExportValidation.Failed.class)
    ResponseEntity<ValidationError> failed(TssExportValidation.Failed error) {
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore())
            .body(new ValidationError(error.code(), error.getMessage(),
                UUID.randomUUID().toString().replace("-", "").substring(0,16), error.total, error.issues));
    }

    @GetMapping("/api/configurations/export-tss")
    ResponseEntity<byte[]> export() {
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.parseMediaType("application/sql;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bd-tss-config.sql\"")
            .body(exporter.export());
    }
}
