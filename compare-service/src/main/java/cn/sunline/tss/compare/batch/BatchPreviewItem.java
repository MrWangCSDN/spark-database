package cn.sunline.tss.compare.batch;

import cn.sunline.tss.compare.task.TaskDatabaseContext;
import com.fasterxml.jackson.annotation.JsonInclude;

public record BatchPreviewItem(long bcompIndex, String configurationName, String module,
                               String timeNode, String verifyBusinessDate, boolean ready,
                               String issueCode, String issueMessage, boolean configurationChanged,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean configurationChangeUnknown,
                               @JsonInclude(JsonInclude.Include.NON_NULL) TaskDatabaseContext databaseContext) {
    public BatchPreviewItem(long bcompIndex, String configurationName, String module,
                            String timeNode, String verifyBusinessDate, boolean ready,
                            String issueCode, String issueMessage, boolean configurationChanged,
                            boolean configurationChangeUnknown) {
        this(bcompIndex, configurationName, module, timeNode, verifyBusinessDate, ready, issueCode, issueMessage,
            configurationChanged, configurationChangeUnknown, null);
    }

    public BatchPreviewItem(long bcompIndex, String configurationName, String module,
                            String timeNode, String verifyBusinessDate, boolean ready,
                            String issueCode, String issueMessage, boolean configurationChanged) {
        this(bcompIndex, configurationName, module, timeNode, verifyBusinessDate, ready, issueCode, issueMessage,
            configurationChanged, false);
    }

    BatchPreviewItem withDatabaseContext(TaskDatabaseContext context) {
        return new BatchPreviewItem(bcompIndex, configurationName, module, timeNode, verifyBusinessDate, ready,
            issueCode, issueMessage, configurationChanged, configurationChangeUnknown, context);
    }
}
