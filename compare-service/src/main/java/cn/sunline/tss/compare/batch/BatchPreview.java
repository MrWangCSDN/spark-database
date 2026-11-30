package cn.sunline.tss.compare.batch;

import cn.sunline.tss.compare.task.TaskDatabaseContext;

import java.util.List;

public record BatchPreview(String fingerprint, String taskBusinessDate, String verifyBusinessDate,
                           int totalCount, int readyCount, int blockedCount, int changedCount,
                           List<BatchPreviewItem> items, TaskDatabaseContext databaseContext) {
    public BatchPreview(String fingerprint, String taskBusinessDate, String verifyBusinessDate,
                        int totalCount, int readyCount, int blockedCount, int changedCount,
                        List<BatchPreviewItem> items) {
        this(fingerprint, taskBusinessDate, verifyBusinessDate, totalCount, readyCount, blockedCount, changedCount,
            items, null);
    }
}
