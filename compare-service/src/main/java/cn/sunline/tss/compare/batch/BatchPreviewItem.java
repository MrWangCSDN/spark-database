package cn.sunline.tss.compare.batch;

import com.fasterxml.jackson.annotation.JsonInclude;

public record BatchPreviewItem(long bcompIndex, String configurationName, String module,
                               String timeNode, String verifyBusinessDate, boolean ready,
                               String issueCode, String issueMessage, boolean configurationChanged,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean configurationChangeUnknown) {
    public BatchPreviewItem(long bcompIndex, String configurationName, String module,
                            String timeNode, String verifyBusinessDate, boolean ready,
                            String issueCode, String issueMessage, boolean configurationChanged) {
        this(bcompIndex, configurationName, module, timeNode, verifyBusinessDate, ready, issueCode, issueMessage,
            configurationChanged, false);
    }
}
