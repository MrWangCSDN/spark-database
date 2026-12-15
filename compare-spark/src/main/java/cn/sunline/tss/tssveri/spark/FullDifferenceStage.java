package cn.sunline.tss.tssveri.spark;

import cn.sunline.tss.compare.storage.FullSampleTables;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.Serializable;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** A run owns private attempt rows until the driver atomically publishes Spark's winning partitions. */
final class FullDifferenceStage {
    static final String BATCH_SIZE_KEY = "spark.compare.fullSampleBatchSize";
    static final int DEFAULT_BATCH_SIZE = 100;
    private static final int MAX_BATCH_SIZE = 10_000;

    static final class InvalidBatchSizeException extends IllegalArgumentException {
        InvalidBatchSizeException() {
            super(BATCH_SIZE_KEY + " 必须是 1 到 " + MAX_BATCH_SIZE + " 之间的整数");
        }
    }

    static int parseBatchSize(String configured) {
        int size;
        try {
            size = Integer.parseInt(configured.trim());
        } catch (NumberFormatException error) {
            throw new InvalidBatchSizeException();
        }
        if (size < 1 || size > MAX_BATCH_SIZE) throw new InvalidBatchSizeException();
        return size;
    }

    static final class PartitionManifest implements Serializable {
        final int partition;
        final long attempt;
        final ResultAggregate totals = new ResultAggregate(0);
        long executeNanos, commitNanos;

        PartitionManifest(int partition, long attempt) {
            this.partition = partition;
            this.attempt = attempt;
        }

        long rows() {
            return Math.addExact(Math.addExact(totals.different, Math.addExact(totals.onlyOrigin, totals.onlyDestination)),
                Math.addExact(totals.duplicateOrigin, totals.duplicateDestination));
        }
    }

    static void start(Connection c,String run,String[] args) throws SQLException {
        try (var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_FULL_RUN_NEW(RUN_ID,BCOMP_INDEX,TASK_BUSI_DATE,TASK_BATCH,TIME_NODE,CREATED_AT) VALUES(?,?,?,?,?,?)")) {
            ps.setString(1,run);
            ps.setLong(2,Long.parseLong(args[6]));
            ps.setString(3,args[7]);
            ps.setString(4,args[8]);
            ps.setString(5,args[9]);
            ps.setString(6,LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
            ps.executeUpdate();
        }
    }

    static void remove(Connection c,String run) throws SQLException {
        try (var ps=c.prepareStatement("DELETE FROM TSS_BCOMP_FULL_RUN_NEW WHERE RUN_ID=?")) {
            ps.setString(1,run);
            ps.executeUpdate();
        }
    }

    static final class Writer implements AutoCloseable {
        private static final ObjectMapper JSON = new ObjectMapper();

        private final Connection connection;
        private final PreparedStatement insert;
        private final FullPartitionProgress progress;
        private final int batchSize;
        private long localNo;
        private int pending;

        Writer(Connection connection,String run,int partition,long attempt) throws SQLException {
            this(connection,new FullPartitionProgress(run,partition,attempt),DEFAULT_BATCH_SIZE);
        }

        Writer(Connection connection,FullPartitionProgress progress,int batchSize) throws SQLException {
            this.progress=progress;
            this.batchSize=batchSize;
            this.connection=connection;
            connection.setAutoCommit(false);
            insert=connection.prepareStatement("""
                INSERT INTO TSS_BCOMP_FULL_STAGE_NEW(RUN_ID,PART_ID,ATTEMPT_ID,LOCAL_NO,LINE_RESULT,COMP_INDEX_STR,
                    DETAIL_JSON,PATTERN_ID,FIELDS_JSON,ORIGIN_ROW_JSON,DESTINATION_ROW_JSON)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """);
            insert.setString(1,progress.run);
            insert.setInt(2,progress.partition);
            insert.setLong(3,progress.attempt);
        }

        void append(SampleRow row,FieldPattern pattern,long occurrences) throws Exception {
            append(row,pattern,occurrences,null,null);
        }

        void append(SampleRow row,FieldPattern pattern,long occurrences,String[] origin,String[] destination) throws Exception {
            String json=row.json();
            insert.setString(5,row.type);
            insert.setString(6,row.key);
            insert.setString(7,json);
            insert.setString(8,pattern==null?row.duplicateSideMarker():pattern.id);
            insert.setString(9,pattern==null?null:pattern.json);
            // A missing side is SQL NULL. A present row can contain JSON nulls at individual positions.
            insert.setString(10,origin==null?null:JSON.writeValueAsString(origin));
            insert.setString(11,destination==null?null:JSON.writeValueAsString(destination));
            for(long n=0;n<occurrences;n++) {
                localNo=Math.incrementExact(localNo);
                insert.setLong(4,localNo);
                insert.addBatch();
                if(++pending==batchSize) flush();
            }
        }

        void flush() throws SQLException {
            if(pending==0) return;
            progress.batchOperation("EXECUTE_BATCH");
            insert.executeBatch();
            insert.clearBatch();
            progress.batchOperation("COMMIT_BATCH");
            connection.commit();
            progress.committed(pending);
            pending=0;
            progress.operation("APPEND");
        }

        public void close() throws SQLException {
            try (insert) {
                // Roll back any incomplete batch. Committed attempt rows are invisible until selected.
                connection.rollback();
            }
        }
    }

    private static final String WINNERS = " FROM TSS_BCOMP_FULL_STAGE_NEW s JOIN TSS_BCOMP_FULL_WIN_NEW w"
        +" ON w.RUN_ID=s.RUN_ID AND w.PART_ID=s.PART_ID AND w.ATTEMPT_ID=s.ATTEMPT_ID WHERE s.RUN_ID=?";

    static void copyWinners(Connection c,long index,String run,List<PartitionManifest> winners,FullPublicationTrace trace) throws SQLException {
        trace.start("REGISTER_WINNERS");
        long offset=0;
        try(var ps=c.prepareStatement("INSERT INTO TSS_BCOMP_FULL_WIN_NEW(RUN_ID,PART_ID,ATTEMPT_ID,ROW_OFFSET) VALUES(?,?,?,?)")) {
            for(var winner:winners) {
                ps.setString(1,run);ps.setInt(2,winner.partition);ps.setLong(3,winner.attempt);ps.setLong(4,offset);
                ps.addBatch();
                offset=Math.addExact(offset,winner.rows());
            }
            ps.executeBatch();
        }
        trace.start("VERIFY_STAGE_COUNTS");
        long[][] counts=new long[winners.size()][5];
        String side="CASE WHEN s.LINE_RESULT='5' THEN s.PATTERN_ID ELSE NULL END";
        try(var ps=c.prepareStatement("SELECT s.PART_ID,s.LINE_RESULT,COUNT(*),"+side+WINNERS+" GROUP BY s.PART_ID,s.LINE_RESULT,"+side)) {
            ps.setString(1,run);
            try(var rs=ps.executeQuery()) {
                while(rs.next()) {
                    int part=rs.getInt(1);
                    int category=switch(rs.getString(2)) {
                        case "2" -> 0; case "3" -> 1; case "4" -> 2;
                        case "5" -> switch(Objects.toString(rs.getString(4),"")) {
                            case "DUP_ORIGIN" -> 3; case "DUP_DESTINATION" -> 4;
                            default -> throw new SQLException("重复核对键暂存记录缺少侧别");
                        };
                        default -> throw new SQLException("未知暂存差异类型");
                    };
                    counts[part][category]=rs.getLong(3);
                }
            }
        }
        for(var winner:winners) {
            long[] stored=counts[winner.partition];
            long[] expected={winner.totals.onlyDestination,winner.totals.onlyOrigin,winner.totals.different,
                winner.totals.duplicateOrigin,winner.totals.duplicateDestination};
            if(!Arrays.equals(expected,stored)) {
                trace.countMismatch(winner.partition,winner.attempt,expected,stored);
                throw new SQLException("全量差异暂存数量与获胜分区不一致");
            }
        }
        trace.start("COPY_TO_ARCHIVE");
        String sql="""
            INSERT INTO %s(RUN_ID,DIFF_NO,LINE_RESULT,COMP_INDEX_STR,ORIGIN_ROW_JSON,
                DESTINATION_ROW_JSON,FIELDS_JSON,DETAIL_JSON,PATTERN_ID)
            SELECT s.RUN_ID,w.ROW_OFFSET+s.LOCAL_NO,s.LINE_RESULT,s.COMP_INDEX_STR,s.ORIGIN_ROW_JSON,
                s.DESTINATION_ROW_JSON,COALESCE(s.FIELDS_JSON,'[]'),s.DETAIL_JSON,s.PATTERN_ID
            """.formatted(FullSampleTables.recordTable(index,1))+WINNERS;
        try(var ps=c.prepareStatement(sql)) {
            ps.setString(1,run);
            // The affected-row count may exceed the 32-bit JDBC executeUpdate return type.
            ps.execute();
        }
    }

    static void publishPatterns(Connection c,String run,long index,String date,long different) throws SQLException {
        if(different==0) return;
        long distinct;
        try(var ps=c.prepareStatement("SELECT COUNT(DISTINCT s.PATTERN_ID),COUNT(s.PATTERN_ID)"+WINNERS+" AND s.LINE_RESULT='4'")) {
            ps.setString(1,run);
            try(var rs=ps.executeQuery()) {
                rs.next();distinct=rs.getLong(1);
                if(rs.getLong(2)!=different) throw new SQLException("字段差异组合暂存不完整");
            }
        }
        var metadata=c.getMetaData();
        boolean mysql=PrimaryKeyHashPlanner.isMysqlFamily(metadata.getDatabaseProductName(),metadata.getURL(),metadata.getDriverName());
        String topLimit=mysql?" LIMIT 127":" FETCH FIRST 127 ROWS ONLY";
        String first=mysql?" LIMIT 1":" FETCH FIRST 1 ROW ONLY";
        var top=new LinkedHashMap<String,Long>();
        try(var ps=c.prepareStatement("SELECT s.PATTERN_ID,COUNT(*) AS ROWS_IN_PATTERN"+WINNERS
                +" AND s.LINE_RESULT='4' GROUP BY s.PATTERN_ID ORDER BY ROWS_IN_PATTERN DESC,s.PATTERN_ID"+topLimit)) {
            ps.setString(1,run);
            try(var rs=ps.executeQuery()) { while(rs.next()) top.put(rs.getString(1),rs.getLong(2)); }
        }
        long remaining=different;
        try(var fields=c.prepareStatement("SELECT s.FIELDS_JSON"+WINNERS+" AND s.PATTERN_ID=?"+first);
            var insert=c.prepareStatement("INSERT INTO TSS_BCOMP_FIELD_DIFF_NEW(BCOMP_INDEX,RESULT_DATE,RUN_ID,PATTERN_ID,FIELDS_JSON,DIFFERENT_COUNT,SAMPLE_COUNT,COLLAPSED_PATTERN_COUNT) VALUES(?,?,?,?,?,?,?,?)")) {
            fields.setString(1,run);
            insert.setLong(1,index);insert.setString(2,date);insert.setString(3,run);
            insert.setLong(8,1);
            for(var entry:top.entrySet()) {
                fields.setString(2,entry.getKey());
                try(var rs=fields.executeQuery()) {
                    if(!rs.next()) throw new SQLException("字段差异组合缺少字段快照");
                    insert.setString(4,entry.getKey());insert.setString(5,rs.getString(1));
                }
                insert.setLong(6,entry.getValue());insert.setLong(7,entry.getValue());insert.addBatch();
                remaining=Math.subtractExact(remaining,entry.getValue());
            }
            if(distinct>top.size()) {
                insert.setString(4,"__OTHER__");insert.setString(5,"[]");insert.setLong(6,remaining);
                insert.setLong(7,remaining);insert.setLong(8,distinct-top.size());insert.addBatch();
            }
            insert.executeBatch();
        }
    }
}
