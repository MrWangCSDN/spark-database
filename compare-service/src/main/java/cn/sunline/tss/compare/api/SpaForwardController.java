package cn.sunline.tss.compare.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class SpaForwardController {
    @GetMapping({
        "/", "/results", "/results/{index}/{date}", "/tasks", "/tasks/{index}/{date}/{batch}/{timeNode}",
        "/full-archives", "/full-archives/{runId}",
        "/difference-rules", "/difference-rules/new", "/difference-rules/{ruleId}",
        "/batches", "/batches/{batchId}",
        "/configurations", "/configurations/{index}", "/databases"
    })
    String forwardManagementRoutes() {
        return "forward:/index.html";
    }
}
