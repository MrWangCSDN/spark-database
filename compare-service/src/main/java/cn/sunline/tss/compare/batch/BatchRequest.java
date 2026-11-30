package cn.sunline.tss.compare.batch;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;

public record BatchRequest(String scope,
                           @JsonDeserialize(contentUsing = StrictBatchIdDeserializer.class) List<Long> configurationIds,
                           @JsonDeserialize(contentUsing = StrictBatchIdDeserializer.class) List<Long> excludedIds,
                           String taskBusinessDate, String verifyBusinessDate, String timeNode,
                           String sourceBatchId, String requestId, String previewFingerprint,
                           @JsonDeserialize(using = StrictBatchIdDeserializer.class) Long originDatabaseId,
                           @JsonDeserialize(using = StrictBatchIdDeserializer.class) Long destinationDatabaseId,
                           @JsonDeserialize(using = StrictBatchBooleanDeserializer.class) Boolean useConfigurationDatabases) {
    public BatchRequest(String scope, List<Long> configurationIds, List<Long> excludedIds,
                        String taskBusinessDate, String verifyBusinessDate, String timeNode,
                        String sourceBatchId, String requestId, String previewFingerprint,
                        Long originDatabaseId, Long destinationDatabaseId) {
        this(scope, configurationIds, excludedIds, taskBusinessDate, verifyBusinessDate, timeNode,
            sourceBatchId, requestId, previewFingerprint, originDatabaseId, destinationDatabaseId, null);
    }

    public BatchRequest(String scope, List<Long> configurationIds, List<Long> excludedIds,
                        String taskBusinessDate, String verifyBusinessDate, String timeNode,
                        String sourceBatchId, String requestId, String previewFingerprint) {
        this(scope, configurationIds, excludedIds, taskBusinessDate, verifyBusinessDate, timeNode,
            sourceBatchId, requestId, previewFingerprint, null, null);
    }
}
