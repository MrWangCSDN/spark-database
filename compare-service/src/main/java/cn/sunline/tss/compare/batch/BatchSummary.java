package cn.sunline.tss.compare.batch;

import cn.sunline.tss.compare.task.TaskDatabaseContext;

public record BatchSummary(String batchId, String taskBusinessDate, String verifyBusinessDate,
                           String createdAt, String sourceBatchId, int totalCount, int waitingCount,
                           int runningCount, int consistentCount, int differenceCount, int failedCount,
                           int cancelledCount, int otherCount, int endedCount, TaskDatabaseContext databaseContext) {
    public BatchSummary(String batchId, String taskBusinessDate, String verifyBusinessDate,
                        String createdAt, String sourceBatchId, int totalCount, int waitingCount,
                        int runningCount, int consistentCount, int differenceCount, int failedCount,
                        int cancelledCount, int otherCount, int endedCount) {
        this(batchId, taskBusinessDate, verifyBusinessDate, createdAt, sourceBatchId, totalCount, waitingCount,
            runningCount, consistentCount, differenceCount, failedCount, cancelledCount, otherCount, endedCount, null);
    }
}
