package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.filter.CurrentDifferenceView;

public record DailyResultSummary(long bcompIndex,String resultDate,String runId,String taskBusiDate,String taskBatch,
    String timeNode,String configurationName,String configurationModule,String reviserName,String reviserUsername,Long originDatabaseId,String originDatabaseName,Long destinationDatabaseId,
    String destinationDatabaseName,long originCount,long destinationCount,long matchedCount,long onlyOriginCount,
    long onlyDestinationCount,long differentCount,int detailLimit,long originSamples,long destinationSamples,
    long differentSamples,String publishedAt,String detailsExpired,String sourceTableName,String configurationDisplayName,String configurationScope,
    long duplicateOriginCount,long duplicateDestinationCount,long duplicateSamples,
    @com.fasterxml.jackson.annotation.JsonIgnore boolean archivePublished,CurrentDifferenceView current) {
    @com.fasterxml.jackson.annotation.JsonProperty
    public long duplicateCount() { return Math.addExact(duplicateOriginCount,duplicateDestinationCount); }
    public DailyResultSummary(long bcompIndex,String resultDate,String runId,String taskBusiDate,String taskBatch,
    String timeNode,String configurationName,String configurationModule,String reviserName,String reviserUsername,Long originDatabaseId,String originDatabaseName,Long destinationDatabaseId,
    String destinationDatabaseName,long originCount,long destinationCount,long matchedCount,long onlyOriginCount,
    long onlyDestinationCount,long differentCount,int detailLimit,long originSamples,long destinationSamples,
    long differentSamples,String publishedAt,String detailsExpired,String sourceTableName,String configurationDisplayName,String configurationScope) {
        this(bcompIndex,resultDate,runId,taskBusiDate,taskBatch,
            timeNode,configurationName,configurationModule,reviserName,reviserUsername,
            originDatabaseId,originDatabaseName,destinationDatabaseId,destinationDatabaseName,originCount,
            destinationCount,matchedCount,onlyOriginCount,onlyDestinationCount,differentCount,
            detailLimit,originSamples,destinationSamples,differentSamples,publishedAt,
            detailsExpired,sourceTableName,configurationDisplayName,configurationScope,0,0,0,false,null);
    }
    DailyResultSummary withCurrent(CurrentDifferenceView view) {
        return new DailyResultSummary(bcompIndex,resultDate,runId,taskBusiDate,taskBatch,
            timeNode,configurationName,configurationModule,reviserName,reviserUsername,
            originDatabaseId,originDatabaseName,destinationDatabaseId,destinationDatabaseName,originCount,
            destinationCount,matchedCount,onlyOriginCount,onlyDestinationCount,differentCount,
            detailLimit,originSamples,destinationSamples,differentSamples,publishedAt,
            detailsExpired,sourceTableName,configurationDisplayName,configurationScope,duplicateOriginCount,duplicateDestinationCount,duplicateSamples,archivePublished,view);
    }
    DailyResultSummary expiredSamples() {
        return new DailyResultSummary(bcompIndex,resultDate,runId,taskBusiDate,taskBatch,timeNode,configurationName,
            configurationModule,reviserName,reviserUsername,originDatabaseId,originDatabaseName,destinationDatabaseId,
            destinationDatabaseName,originCount,destinationCount,matchedCount,onlyOriginCount,onlyDestinationCount,
            differentCount,detailLimit,0,0,0,publishedAt,"1",sourceTableName,configurationDisplayName,configurationScope,
            duplicateOriginCount,duplicateDestinationCount,0,archivePublished,current);
    }
    public DailyResultSummary(long bcompIndex,String resultDate,String runId,String taskBusiDate,String taskBatch,
            String timeNode,String configurationName,String configurationModule,String reviserName,String reviserUsername,Long originDatabaseId,String originDatabaseName,
            Long destinationDatabaseId,String destinationDatabaseName,long originCount,long destinationCount,long matchedCount,
            long onlyOriginCount,long onlyDestinationCount,long differentCount,int detailLimit,long originSamples,
            long destinationSamples,long differentSamples,String publishedAt,String detailsExpired) {
        this(bcompIndex,resultDate,runId,taskBusiDate,taskBatch,timeNode,configurationName,configurationModule,reviserName,reviserUsername,
            originDatabaseId,originDatabaseName,destinationDatabaseId,destinationDatabaseName,originCount,destinationCount,
            matchedCount,onlyOriginCount,onlyDestinationCount,differentCount,detailLimit,originSamples,destinationSamples,
            differentSamples,publishedAt,detailsExpired,null,null,null);
    }
    public DailyResultSummary(long bcompIndex,String resultDate,String runId,String taskBusiDate,String taskBatch,
            String timeNode,String configurationName,String configurationModule,Long originDatabaseId,String originDatabaseName,
            Long destinationDatabaseId,String destinationDatabaseName,long originCount,long destinationCount,long matchedCount,
            long onlyOriginCount,long onlyDestinationCount,long differentCount,int detailLimit,long originSamples,
            long destinationSamples,long differentSamples,String publishedAt,String detailsExpired) {
        this(bcompIndex,resultDate,runId,taskBusiDate,taskBatch,timeNode,configurationName,configurationModule,null,null,
            originDatabaseId,originDatabaseName,destinationDatabaseId,destinationDatabaseName,originCount,destinationCount,
            matchedCount,onlyOriginCount,onlyDestinationCount,differentCount,detailLimit,originSamples,destinationSamples,
            differentSamples,publishedAt,detailsExpired);
    }
}
