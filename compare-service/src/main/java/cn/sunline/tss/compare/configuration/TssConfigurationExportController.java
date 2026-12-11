package cn.sunline.tss.compare.configuration;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TssConfigurationExportController {
    private final TssConfigurationExporter exporter;

    TssConfigurationExportController(TssConfigurationExporter exporter) {
        this.exporter = exporter;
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
