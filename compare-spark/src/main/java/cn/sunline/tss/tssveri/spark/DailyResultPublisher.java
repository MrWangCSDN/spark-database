package cn.sunline.tss.tssveri.spark;

import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Publish the daily summary, samples or full archive, and task completion in one metadata transaction. */
final class DailyResultPublisher {
    private static final String RESULT_COLUMNS = """
        BCOMP_INDEX,RESULT_DATE,RUN_ID,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CONFIGURATION_NAME,CONFIGURATION_MODULE,
        SOURCE_TABLE_NAME,CONFIGURATION_DISPLAY_NAME,CONFIGURATION_SCOPE,REVISER_NAME,REVISER_USERNAME,
        ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME,
        ORIGIN_COUNT,DESTINATION_COUNT,MATCHED_COUNT,ONLY_ORIGIN_COUNT,ONLY_DESTINATION_COUNT,DIFFERENT_COUNT,
        DETAIL_LIMIT,ORIGIN_SAMPLES,DESTINATION_SAMPLES,DIFFERENT_SAMPLES,PUBLISHED_AT,DETAILS_EXPIRED,
        FIELD_COUNTS_VERSION,FIELD_COUNTS_SIZE,QUERY_CONTEXT_JSON,FULL_ARCHIVE_VERSION,
        DUPLICATE_ORIGIN_COUNT,DUPLICATE_DESTINATION_COUNT,DUPLICATE_SAMPLES
        """;

    static final class TaskDatabaseContextException extends SQLException {
        TaskDatabaseContextException(String reason) {super("TASK_DATABASE_CONTEXT_INVALID: "+reason);}
    }
    record Context(String code,String module,String reviserName,String reviserUsername,Long originId,String originName,Long destinationId,String destinationName,
                   String sourceTableName,String configurationDisplayName,String configurationScope,String queryContextJson) {
        Context(String code,String module,String reviserName,String reviserUsername,Long originId,String originName,Long destinationId,String destinationName,
                String sourceTableName,String configurationDisplayName,String configurationScope) {
            this(code,module,reviserName,reviserUsername,originId,originName,destinationId,destinationName,
                sourceTableName,configurationDisplayName,configurationScope,null);
        }
        Context(String code,String module,String reviserName,String reviserUsername,Long originId,String originName,Long destinationId,String destinationName) {
            this(code,module,reviserName,reviserUsername,originId,originName,destinationId,destinationName,code,code,null);
        }
        Context(String name,String module,Long originId,String originName,Long destinationId,String destinationName) {
            this(name,module,null,null,originId,originName,destinationId,destinationName);
        }
        Context withQueryContext(String queryContextJson) {
            return new Context(code,module,reviserName,reviserUsername,originId,originName,destinationId,destinationName,
                sourceTableName,configurationDisplayName,configurationScope,queryContextJson);
        }
    }
    record RunConfiguration(Context context,String recordQueryConfig) {}

    static Context context(Connection connection,long index) throws SQLException {
        return configuration(connection,index).context();
    }

    private static RunConfiguration configuration(Connection connection,long index) throws SQLException {
        try(var ps=connection.prepareStatement("SELECT c.BCOMP_NAME,c.BCOMP_MODULE,c.REVISER_NAME,c.REVISER_USERNAME,s.ORIG_DATABASE_ID,o.DATABASE_NAME,s.DEST_DATABASE_ID,d.DATABASE_NAME,COALESCE(c.SOURCE_TABLE_NAME,c.BCOMP_NAME),COALESCE(c.CONFIGURATION_NAME,c.BCOMP_NAME),c.CONFIGURATION_SCOPE,s.RECORD_QUERY_CONFIG FROM TSS_BCOMP_CONF_NEW c JOIN TSS_BCOMP_TABLE_SQL_NEW s ON s.BCOMP_INDEX=c.BCOMP_INDEX LEFT JOIN TSS_BCOMP_DATABASE_CONFIG_NEW o ON o.DATABASE_ID=s.ORIG_DATABASE_ID LEFT JOIN TSS_BCOMP_DATABASE_CONFIG_NEW d ON d.DATABASE_ID=s.DEST_DATABASE_ID WHERE c.BCOMP_INDEX=?")) {
            ps.setLong(1,index);
            try(var rs=ps.executeQuery()) {
                if(!rs.next()) throw new SQLException("任务结果配置不存在");
                Context context=new Context(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getObject(5,Long.class),rs.getString(6),rs.getObject(7,Long.class),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11));
                return new RunConfiguration(context,rs.getString(12));
            }
        }
    }
    static RunConfiguration runConfiguration(Connection connection,String[] args) throws SQLException {
        long index=Long.parseLong(args[6]);
        RunConfiguration configuration=configuration(connection,index);
        Context configured=configuration.context();
        try(var ps=connection.prepareStatement("SELECT ORIGIN_DATABASE_ID,ORIGIN_DATABASE_NAME,DESTINATION_DATABASE_ID,DESTINATION_DATABASE_NAME FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=? AND TASK_BUSI_DATE=? AND TASK_BATCH=? AND BCOMP_TIME_NODE=?")) {
            ps.setLong(1,index);ps.setString(2,args[7]);ps.setString(3,args[8]);ps.setString(4,args[9]);
            try(var rs=ps.executeQuery()) {
                if(!rs.next())throw new TaskDatabaseContextException("任务连接记录不存在");
                Long origin=rs.getObject(1,Long.class),destination=rs.getObject(3,Long.class);
                String originName=rs.getString(2),destinationName=rs.getString(4);
                if(rs.next())throw new TaskDatabaseContextException("任务连接记录不唯一");
                if(origin==null && destination==null)return configuration;
                if(origin==null || destination==null || origin<=0 || destination<=0)
                    throw new TaskDatabaseContextException("任务两侧连接快照不完整");
                Context taskContext=new Context(configured.code(),configured.module(),configured.reviserName(),configured.reviserUsername(),
                    origin,originName,destination,destinationName,configured.sourceTableName(),
                    configured.configurationDisplayName(),configured.configurationScope());
                return new RunConfiguration(taskContext,configuration.recordQueryConfig());
            }
        }
    }
    private static void addSample(PreparedStatement ps,long index,String[] args,String date,String type,int number,SampleRow row,String patternId) throws Exception {
        ps.setLong(1,index);ps.setString(2,args[7]);ps.setString(3,args[8]);ps.setString(4,row.key);
        ps.setString(5,type);ps.setString(6,date);ps.setInt(7,number);ps.setString(8,row.json());ps.setString(9,patternId);ps.addBatch();
    }
    static String resultDate(String[] args) {
        String value=args[20]==null||args[20].isBlank()?args[7]:args[20];
        LocalDate.parse(value,DateTimeFormatter.BASIC_ISO_DATE);
        return value;
    }
    @FunctionalInterface
    private interface DetailWriter {
        void write(Connection c,long index,String date,String run) throws Exception;
    }

    static void publish(Connection c,String[] args,Context context,ResultAggregate result) throws Exception {
        publish(c,args,context,result,new ComparisonTiming(0,false));
    }

    static void publish(Connection c,String[] args,Context context,ResultAggregate result,ComparisonTiming timing) throws Exception {
        if(result.patternCount()!=result.different) throw new IllegalArgumentException("字段组合计数与差异总数不一致");
        var trace=new FullPublicationTrace(null,timing);
        publish(c,args,context,result,UUID.randomUUID().toString(),result.limit,
            result.samples("3").size(),result.samples("2").size(),result.patternSampleCount(),result.samples("5").size(),trace,
            (conn,index,date,run)->{
                trace.start("WRITE_SAMPLES");
                writeSamples(conn,index,date,run,args,result);
            });
    }

    static void publishFull(Connection c,String[] args,Context context,String run,
            List<FullDifferenceStage.PartitionManifest> manifests,int partitions) throws Exception {
        publishFull(c,args,context,run,manifests,partitions,new ComparisonTiming(0,false));
    }

    static void publishFull(Connection c,String[] args,Context context,String run,
            List<FullDifferenceStage.PartitionManifest> manifests,int partitions,ComparisonTiming timing) throws Exception {
        var trace=new FullPublicationTrace(run,timing);
        try {
            trace.start("VERIFY_MANIFESTS");
            if(manifests.size()!=partitions || partitions<1 || partitions>4) throw new SQLException("全量差异获胜分区不完整");
            var winners=new ArrayList<>(manifests);
            winners.sort(Comparator.comparingInt(manifest->manifest.partition));
            var totals=new ResultAggregate(0);
            for(int i=0;i<partitions;i++) {
                var manifest=winners.get(i);
                if(manifest.partition!=i) throw new SQLException("全量差异获胜分区重复或缺失");
                totals.merge(manifest.totals);
            }
            publish(c,args,context,totals,run,-1,totals.onlyOrigin,totals.onlyDestination,totals.different,
                Math.addExact(totals.duplicateOrigin,totals.duplicateDestination),trace,
                (conn,index,date,version)->{
                    trace.start("ARCHIVE_HEADER");
                    archiveCurrentResult(conn,index,date,version);
                    FullDifferenceStage.copyWinners(conn,index,version,winners,trace);
                    trace.start("WRITE_FIELD_PATTERNS");
                    FullDifferenceStage.publishPatterns(conn,version,index,date,totals.different);
                });
        } catch(Exception | Error error) {
            trace.failed(error);
            throw error;
        }
    }

    private static void archiveCurrentResult(Connection c,long index,String date,String run) throws SQLException {
        String sql="INSERT INTO TSS_BCOMP_FULL_ARCHIVE_NEW("+RESULT_COLUMNS+",RECORD_STORAGE_VERSION) SELECT "+RESULT_COLUMNS+",1"
            +" FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID=?";
        try(var ps=c.prepareStatement(sql)) {
            ps.setLong(1,index);ps.setString(2,date);ps.setString(3,run);
            if(ps.executeUpdate()!=1) throw new SQLException("全量差异归档摘要不完整");
        }
    }

    private static void publish(Connection c,String[] args,Context context,ResultAggregate result,String runId,int detailLimit,
            long originSaved,long destinationSaved,long differentSaved,long duplicateSaved,FullPublicationTrace trace,DetailWriter details) throws Exception {
        trace.start("BEGIN_PUBLICATION");
        if(!c.getAutoCommit()) throw new SQLException("结果发布需要独立连接事务");
        result.validateFieldCounts();
        var fieldCounts=result.fieldCounts();
        long index=Long.parseLong(args[6]);String date=resultDate(args);
        String now=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        c.setAutoCommit(false);
        Throwable failure=null;
        boolean transactionResolved=false;
        try {
            trace.start("LOCK_TASK");
            try(var ps=c.prepareStatement("SELECT TASK_STATE FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=? AND TASK_BUSI_DATE=? AND TASK_BATCH=? AND BCOMP_TIME_NODE=? FOR UPDATE")) {
                ps.setLong(1,index);ps.setString(2,args[7]);ps.setString(3,args[8]);ps.setString(4,args[9]);
                try(var rs=ps.executeQuery()) { if(!rs.next()||!"2".equals(rs.getString(1))) throw new SQLException("任务已结束或不再拥有发布资格"); }
            }
            trace.start("LOCK_DAILY_RESULT");
            try(var ps=c.prepareStatement("SELECT RUN_ID FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? FOR UPDATE")) {
                ps.setLong(1,index);ps.setString(2,date);try(var rs=ps.executeQuery()){ while(rs.next()) { /* lock existing publication */ } }
            }
            trace.start("WRITE_DAILY_SUMMARY");
            for(String table:new String[]{"TSS_BCOMP_DTL_NEW","TSS_BCOMP_FIELD_DIFF_NEW","TSS_BCOMP_FIELD_COUNT_NEW","TSS_BCOMP_RESULT_NEW"}) {
                try(var ps=c.prepareStatement("DELETE FROM "+table+" WHERE BCOMP_INDEX=? AND RESULT_DATE=?")) { ps.setLong(1,index);ps.setString(2,date);ps.execute(); }
            }
            try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_RESULT_NEW("+RESULT_COLUMNS
                    +") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'0',1,?,?,?,?,?,?)")) {
                int i=1;ps.setLong(i++,index);ps.setString(i++,date);ps.setString(i++,runId);ps.setString(i++,args[7]);ps.setString(i++,args[8]);ps.setString(i++,args[9]);ps.setString(i++,context.code());ps.setString(i++,context.module());
                ps.setString(i++,context.sourceTableName());ps.setString(i++,context.configurationDisplayName());ps.setString(i++,context.configurationScope());
                ps.setString(i++,context.reviserName());ps.setString(i++,context.reviserUsername());
                ps.setObject(i++,context.originId());ps.setString(i++,context.originName());ps.setObject(i++,context.destinationId());ps.setString(i++,context.destinationName());
                ps.setLong(i++,result.originCount());ps.setLong(i++,result.destinationCount());ps.setLong(i++,result.matched);ps.setLong(i++,result.onlyOrigin);ps.setLong(i++,result.onlyDestination);ps.setLong(i++,result.different);
                ps.setInt(i++,detailLimit);ps.setLong(i++,originSaved);ps.setLong(i++,destinationSaved);ps.setLong(i++,differentSaved);ps.setString(i++,now);ps.setInt(i++,fieldCounts.size());
                ps.setString(i++,context.queryContextJson());ps.setInt(i++,detailLimit==-1?1:0);
                ps.setLong(i++,result.duplicateOrigin);ps.setLong(i++,result.duplicateDestination);ps.setLong(i,duplicateSaved);
                ps.executeUpdate();
            }
            try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_FIELD_COUNT_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,FIELD_NAME,DIFFERENT_COUNT) VALUES(?,?,?,?,?)")) {
                for(var field:fieldCounts.entrySet()) {
                    ps.setLong(1,index);ps.setString(2,date);ps.setString(3,runId);
                    ps.setString(4,field.getKey());ps.setLong(5,field.getValue());ps.addBatch();
                }
                ps.executeBatch();
            }
            details.write(c,index,date,runId);
            trace.start("COMPLETE_TASK");
            try(var ps=c.prepareStatement("UPDATE TSS_BCOMP_TASK_NEW SET FILE1_ACOUNT=?,FILE2_ACOUNT=?,FILE1_SCOUNT=?,FILE2_SCOUNT=?,FILE1_FCOUNT=?,FILE2_FCOUNT=?,TASK_STATE='3',TASK_RESULT=?,FTASK_REASON=NULL,END_DATETIME=?,RESULT_DATE=? WHERE BCOMP_INDEX=? AND TASK_BUSI_DATE=? AND TASK_BATCH=? AND BCOMP_TIME_NODE=? AND TASK_STATE='2'")) {
                ps.setLong(1,result.originCount());ps.setLong(2,result.destinationCount());ps.setLong(3,result.matched);ps.setLong(4,result.matched);ps.setLong(5,Math.addExact(result.different,result.onlyDestination));ps.setLong(6,Math.addExact(result.different,result.onlyOrigin));
                ps.setString(7,result.onlyOrigin==0&&result.onlyDestination==0&&result.different==0&&result.duplicateOrigin==0&&result.duplicateDestination==0?"2":"1");ps.setString(8,now);ps.setString(9,date);ps.setLong(10,index);ps.setString(11,args[7]);ps.setString(12,args[8]);ps.setString(13,args[9]);
                if(ps.executeUpdate()!=1) throw new SQLException("任务发布身份已变化");
            }
            trace.start("COMMIT_PUBLICATION");
            c.commit();
            transactionResolved=true;
            trace.done();
        } catch(Exception | Error error) {
            failure=error;
            trace.failed(error);
            trace.start("ROLLBACK_PUBLICATION");
            try {
                c.rollback();
                transactionResolved=true;
                trace.done();
            } catch(Exception | Error rollbackError) {
                trace.failed(rollbackError);
                if(rollbackError!=error) error.addSuppressed(rollbackError);
            }
            throw error;
        } finally {
            // Never reset after failed rollback: enabling autocommit could commit partial writes.
            // The caller owns this connection and closes it; publication is not blindly retried.
            if(transactionResolved) {
                trace.start("RESTORE_AUTOCOMMIT");
                try { c.setAutoCommit(true); trace.done(); }
                catch(Exception | Error resetError) {
                    trace.failed(resetError);
                    if(failure==null) throw resetError;
                    if(resetError!=failure) failure.addSuppressed(resetError);
                }
            }
        }
    }
    private static void writeSamples(Connection c,long index,String date,String runId,String[] args,ResultAggregate result) throws Exception {
        try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_FIELD_DIFF_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT,COLLAPSED_PATTERN_COUNT) VALUES(?,?,?,?,?,?,?,?)")) {
            for(var pattern:result.patterns()) {
                ps.setLong(1,index);ps.setString(2,date);ps.setString(3,runId);
                ps.setString(4,pattern.id);ps.setString(5,pattern.json);ps.setLong(6,pattern.count);ps.setInt(7,pattern.sampleCount());ps.setInt(8,pattern.collapsedPatternCount);ps.addBatch();
            }
            ps.executeBatch();
        }
        try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_DTL_NEW(BCOMP_INDEX,TASK_DATE,TASK_BATCH,COMP_INDEX_STR,LINE_RESULT,RESULT_DATE,SAMPLE_NO,DETAIL_JSON,PATTERN_ID) VALUES(?,?,?,?,?,?,?,?,?)")) {
            int batchCount=0;
            for(String type:new String[]{"2","3","5"}) {
                int n=0;
                for(SampleRow row:result.samples(type)) {
                    addSample(ps,index,args,date,type,++n,row,row.duplicateSideMarker());batchCount++;
                    if(batchCount%100==0) {ps.executeBatch();ps.clearBatch();}
                }
            }
            int n=0;
            for(var pattern:result.patterns()) if(!"__OTHER__".equals(pattern.id)) for(SampleRow row:pattern.sampleRows()) {
                addSample(ps,index,args,date,"4",++n,row,pattern.id);batchCount++;
                if(batchCount%100==0) {ps.executeBatch();ps.clearBatch();}
            }
            ps.executeBatch();ps.clearBatch();
        }
    }
}
