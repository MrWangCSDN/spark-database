package cn.sunline.tss.compare.result;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.LinkedHashSet;

/** Legacy rows have no publication timestamp: uncertain task ages protect their whole identity. */
public final class LegacyDifferenceRetention {
    private static final int MAX_INVALID_TIMESTAMPS=4096;
    private static final int BATCH_SIZE=100;
    private static final String IDENTITY="t.BCOMP_INDEX=TSS_BCOMP_DTL_NEW.BCOMP_INDEX"
        +" AND t.TASK_BUSI_DATE=TSS_BCOMP_DTL_NEW.TASK_DATE AND t.TASK_BATCH=TSS_BCOMP_DTL_NEW.TASK_BATCH";
    private record Age(String state,String endedAt) {}
    private record Key(long index,String date,String batch) {}
    private LegacyDifferenceRetention() {}

    public static boolean expired(JdbcTemplate jdbc,long index,String date,String batch,String cutoff) {
        return !verifiedEnds(jdbc,new Key(index,date,batch),cutoff).isEmpty();
    }

    private static List<String> verifiedEnds(JdbcTemplate jdbc,Key key,String cutoff) {
        var ages=jdbc.query("SELECT TASK_STATE,END_DATETIME FROM TSS_BCOMP_TASK_NEW WHERE BCOMP_INDEX=? AND TASK_BUSI_DATE=? AND TASK_BATCH=?",
            (rs,n)->new Age(rs.getString(1),rs.getString(2)),key.index(),key.date(),key.batch());
        var ends=new LinkedHashSet<String>();
        for(var age:ages) {
            if(!terminal(age.state()) || !DifferenceRetention.validTimestamp(age.endedAt())
                || !DifferenceRetention.expired(age.endedAt(),cutoff))return List.of();
            ends.add(age.endedAt());
        }
        return List.copyOf(ends);
    }

    private static boolean terminal(String state) {return "3".equals(state)||"4".equals(state)||"5".equals(state);}

    /** Uses the caller's transaction; task state and age are rechecked by the delete itself. */
    public static long clean(JdbcTemplate jdbc,String cutoff) {
        if(!TransactionSynchronizationManager.isActualTransactionActive() || jdbc.getDataSource()==null
            || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))
            throw new IllegalStateException("历史差异清理必须在调用方数据源事务内执行");
        if(!DifferenceRetention.validTimestamp(cutoff))throw new IllegalArgumentException("历史差异清理截止时间必须是有效的14位日期时间");
        var invalid=new LinkedHashSet<String>();
        jdbc.query(connection->{
            var statement=connection.prepareStatement("SELECT DISTINCT t.END_DATETIME FROM TSS_BCOMP_TASK_NEW t"
                +" WHERE t.TASK_STATE IN ('3','4','5') AND t.END_DATETIME IS NOT NULL"
                +" AND CHAR_LENGTH(t.END_DATETIME)=14 AND t.END_DATETIME<?"
                +" AND EXISTS (SELECT 1 FROM TSS_BCOMP_DTL_NEW WHERE RESULT_DATE IS NULL AND "+IDENTITY+")");
            statement.setFetchSize(256);statement.setString(1,cutoff);return statement;
        },(RowCallbackHandler)rs->{
            String value=rs.getString(1);
            if(value==null || value.length()!=14)throw new DataIntegrityViolationException("无法可靠读取历史任务结束时间");
            if(!DifferenceRetention.validTimestamp(value) && !invalid.contains(value)) {
                if(invalid.size()==MAX_INVALID_TIMESTAMPS)throw new DataIntegrityViolationException("无法可靠判定的历史任务结束时间超过安全上限");
                invalid.add(value);
            }
        });
        long removed=0;
        Key after=null;
        while(true) {
            var keys=candidates(jdbc,after);
            for(var key:keys) {
                var ends=verifiedEnds(jdbc,key,cutoff);
                if(!ends.isEmpty())removed=Math.addExact(removed,remove(jdbc,key,ends));
            }
            if(keys.size()<BATCH_SIZE)return removed;
            after=keys.get(keys.size()-1);
        }
    }

    private static List<Key> candidates(JdbcTemplate jdbc,Key after) {
        String sql="SELECT DISTINCT BCOMP_INDEX,TASK_DATE,TASK_BATCH FROM TSS_BCOMP_DTL_NEW"
            +" WHERE RESULT_DATE IS NULL AND BCOMP_INDEX IS NOT NULL AND TASK_DATE IS NOT NULL AND TASK_BATCH IS NOT NULL"
            +" AND EXISTS (SELECT 1 FROM TSS_BCOMP_TASK_NEW t WHERE "+IDENTITY+")";
        if(after!=null)sql+=" AND (BCOMP_INDEX>? OR (BCOMP_INDEX=? AND TASK_DATE>?)"
            +" OR (BCOMP_INDEX=? AND TASK_DATE=? AND TASK_BATCH>?))";
        String ordered=sql+" ORDER BY BCOMP_INDEX,TASK_DATE,TASK_BATCH";
        return jdbc.query(connection->{
            var statement=connection.prepareStatement(ordered);statement.setMaxRows(BATCH_SIZE);
            if(after!=null) {
                statement.setLong(1,after.index());statement.setLong(2,after.index());statement.setString(3,after.date());
                statement.setLong(4,after.index());statement.setString(5,after.date());statement.setString(6,after.batch());
            }
            return statement;
        },(rs,n)->new Key(rs.getLong(1),rs.getString(2),rs.getString(3)));
    }

    private static long remove(JdbcTemplate jdbc,Key key,List<String> verifiedEnds) {
        var parameters=new ArrayList<Object>();
        parameters.add(key.index());parameters.add(key.date());parameters.add(key.batch());parameters.addAll(verifiedEnds);
        // Whitelist strictly parsed ASCII timestamps, then recheck every task in this statement.
        // New/changed invalid timestamps cannot slip through an earlier blacklist scan.
        String sql="DELETE FROM TSS_BCOMP_DTL_NEW WHERE RESULT_DATE IS NULL AND BCOMP_INDEX=? AND TASK_DATE=? AND TASK_BATCH=?"
            +" AND EXISTS (SELECT 1 FROM TSS_BCOMP_TASK_NEW t WHERE "+IDENTITY+")"
            +" AND NOT EXISTS (SELECT 1 FROM TSS_BCOMP_TASK_NEW t WHERE "+IDENTITY
            +" AND (t.TASK_STATE IS NULL OR OCTET_LENGTH(t.TASK_STATE)<>1 OR t.TASK_STATE NOT IN ('3','4','5')"
            +" OR t.END_DATETIME IS NULL OR CHAR_LENGTH(t.END_DATETIME)<>14 OR OCTET_LENGTH(t.END_DATETIME)<>14"
            +" OR t.END_DATETIME NOT IN ("+String.join(",",Collections.nCopies(verifiedEnds.size(),"?"))+")))";
        long affected=jdbc.execute(sql,(PreparedStatementCallback<Long>)statement->{
            for(int i=0;i<parameters.size();i++)statement.setObject(i+1,parameters.get(i));
            return statement.executeLargeUpdate();
        });
        if(affected<0)throw new DataIntegrityViolationException("数据库未返回可靠的历史差异删除数量");
        return affected;
    }
}
