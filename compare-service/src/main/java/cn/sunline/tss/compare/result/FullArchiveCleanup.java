package cn.sunline.tss.compare.result;

import cn.sunline.tss.compare.storage.FullSampleTables;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;

/** Removes expired archive versions in the caller's metadata transaction. */
public final class FullArchiveCleanup {
    public static final int RETENTION_DAYS=7;
    private static final int BATCH_SIZE=100;
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuuMMddHHmmss",Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT);
    private record Header(String published,int storageVersion) {}
    private record Key(long index,String date,String runId) {}

    public record Summary(long deletedArchives,long deletedRecords) {}

    private FullArchiveCleanup() {}

    public static String cutoff(Clock clock) {
        return LocalDate.now(clock).minusDays(RETENTION_DAYS-1L).atStartOfDay().format(TIME);
    }

    public static Summary clean(JdbcTemplate jdbc,String cutoff) {
        validate(jdbc,cutoff);
        long archives=0,records=0;
        Key after=null;
        while(true) {
            var keys=candidates(jdbc,cutoff,after);
            var removed=remove(jdbc,cutoff,keys);
            archives=Math.addExact(archives,removed.deletedArchives());
            records=Math.addExact(records,removed.deletedRecords());
            if(keys.size()<BATCH_SIZE) return new Summary(archives,records);
            after=keys.get(keys.size()-1);
        }
    }

    static boolean cleanBatch(JdbcTemplate jdbc,String cutoff) {
        validate(jdbc,cutoff);
        var keys=candidates(jdbc,cutoff,null);
        remove(jdbc,cutoff,keys);
        return keys.size()==BATCH_SIZE;
    }

    private static void validate(JdbcTemplate jdbc,String cutoff) {
        if(!TransactionSynchronizationManager.isActualTransactionActive() || jdbc.getDataSource()==null
            || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("全量存档清理必须在调用方数据源事务内执行");
        }
        try {
            if(cutoff!=null && cutoff.length()==14 && LocalDateTime.parse(cutoff,TIME).getYear()>0) return;
        } catch(DateTimeParseException ignored) {
            // Reject invalid dates before reading or deleting versions.
        }
        throw new IllegalArgumentException("全量存档清理截止时间必须是有效的14位日期时间");
    }

    private static List<Key> candidates(JdbcTemplate jdbc,String cutoff,Key after) {
        String sql="SELECT BCOMP_INDEX,RESULT_DATE,RUN_ID FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE PUBLISHED_AT<?";
        if(after!=null) sql+=" AND (BCOMP_INDEX>? OR (BCOMP_INDEX=? AND RESULT_DATE>?)"
            +" OR (BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID>?))";
        String ordered=sql+" ORDER BY BCOMP_INDEX,RESULT_DATE,RUN_ID";
        return jdbc.query(connection->{
            var ps=connection.prepareStatement(ordered);
            ps.setMaxRows(BATCH_SIZE);
            ps.setString(1,cutoff);
            if(after!=null) {
                ps.setLong(2,after.index());
                ps.setLong(3,after.index());
                ps.setString(4,after.date());
                ps.setLong(5,after.index());
                ps.setString(6,after.date());
                ps.setString(7,after.runId());
            }
            return ps;
        },(rs,n)->new Key(rs.getLong(1),rs.getString(2),rs.getString(3)));
    }

    private static Summary remove(JdbcTemplate jdbc,String cutoff,List<Key> keys) {
        long archives=0,records=0;
        for(var key:keys) {
            // Share the publisher's lock on the daily key before locking a version.
            var daily=jdbc.queryForList("""
                SELECT RUN_ID FROM TSS_BCOMP_RESULT_NEW WHERE BCOMP_INDEX=? AND RESULT_DATE=? FOR UPDATE
                """,String.class,key.index(),key.date());
            var headers=jdbc.query("""
                SELECT PUBLISHED_AT,RECORD_STORAGE_VERSION FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=? FOR UPDATE
                """,(rs,n)->new Header(rs.getString(1),rs.getInt(2)),key.runId());
            if(headers.isEmpty() || headers.get(0).published().compareTo(cutoff)>=0) continue;
            String table=FullSampleTables.recordTable(key.index(),headers.get(0).storageVersion());
            long rawCount=jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE RUN_ID=?",Long.class,key.runId());
            long deleted=jdbc.execute("DELETE FROM TSS_BCOMP_FULL_ARCHIVE_NEW WHERE RUN_ID=?",
                (PreparedStatementCallback<Long>)ps->{
                    ps.setString(1,key.runId());
                    return ps.executeLargeUpdate();
                });
            if(deleted!=1) throw new DataIntegrityViolationException("全量存档清理的结果版本已变化");
            if(daily.contains(key.runId())) {
                jdbc.update("""
                    UPDATE TSS_BCOMP_RESULT_NEW SET DETAILS_EXPIRED='1',ORIGIN_SAMPLES=0,DESTINATION_SAMPLES=0,DIFFERENT_SAMPLES=0
                    WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID=?
                    """,key.index(),key.date(),key.runId());
                jdbc.update("""
                    UPDATE TSS_BCOMP_FIELD_DIFF_NEW SET SAMPLE_COUNT=0
                    WHERE BCOMP_INDEX=? AND RESULT_DATE=? AND RUN_ID=?
                    """,key.index(),key.date(),key.runId());
            }
            archives=Math.incrementExact(archives);
            records=Math.addExact(records,rawCount);
        }
        return new Summary(archives,records);
    }
}
