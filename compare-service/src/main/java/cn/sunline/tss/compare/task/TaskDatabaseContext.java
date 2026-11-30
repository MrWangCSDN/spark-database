package cn.sunline.tss.compare.task;

/** Connection identity only. contextSource distinguishes recorded tasks from configuration fallback. */
public record TaskDatabaseContext(Long originDatabaseId, String originDatabaseName,
                                  Long destinationDatabaseId, String destinationDatabaseName,
                                  String contextSource) {
    public TaskDatabaseContext(Long originDatabaseId,String originDatabaseName,
                               Long destinationDatabaseId,String destinationDatabaseName) {
        this(originDatabaseId,originDatabaseName,destinationDatabaseId,destinationDatabaseName,null);
    }
}
