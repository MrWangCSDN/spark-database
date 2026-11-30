package cn.sunline.tss.compare;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** 仅访问既有表，不创建或修改配置表。 */
@Repository
public class LegacyRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private static final String IDENTITY = "BCOMP_INDEX=? AND TASK_BUSI_DATE=? AND TASK_BATCH=?";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    public LegacyRepository(DataSource source, @Value("${compare.jdbc-query-timeout-seconds:30}") int queryTimeout) {
        jdbc = new JdbcTemplate(source); jdbc.setQueryTimeout(queryTimeout);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    }
    public synchronized Task claim() {
        return transaction.execute(status -> {
            // 原Spark最终更新不区分时点，故不能领取三元身份有多行的任务。
            String sql = "SELECT t.BCOMP_INDEX,t.TASK_BUSI_DATE,t.TASK_BATCH,t.BCOMP_TIME_NODE,t.VERIFY_BUSINESS_DATE,"
                + "t.ORIGIN_DATABASE_ID,t.ORIGIN_DATABASE_NAME,t.DESTINATION_DATABASE_ID,t.DESTINATION_DATABASE_NAME "
                + "FROM TSS_BCOMP_TASK_NEW t WHERE t.TASK_STATE='1' "
                + "AND NOT EXISTS(SELECT 1 FROM TSS_BCOMP_TASK_NEW r WHERE r.BCOMP_INDEX=t.BCOMP_INDEX AND r.TASK_STATE='2' AND COALESCE(NULLIF(r.VERIFY_BUSINESS_DATE,''),r.TASK_BUSI_DATE)=COALESCE(NULLIF(t.VERIFY_BUSINESS_DATE,''),t.TASK_BUSI_DATE)) "
                + "AND EXISTS (SELECT 1 FROM TSS_BCOMP_CONF_NEW c WHERE c.BCOMP_INDEX=t.BCOMP_INDEX AND c.BCOMP_TYPE='2') "
                + "AND (SELECT COUNT(*) FROM TSS_BCOMP_TASK_NEW d WHERE d.BCOMP_INDEX=t.BCOMP_INDEX "
                + "AND d.TASK_BUSI_DATE=t.TASK_BUSI_DATE AND d.TASK_BATCH=t.TASK_BATCH)=1 ORDER BY t.BCOMP_INDEX";
            List<Task> tasks = jdbc.query(connection -> {
                var ps = connection.prepareStatement(sql); ps.setMaxRows(1); ps.setFetchSize(1); return ps;
            }, (rs, n) -> task(rs));
            if (tasks.isEmpty()) return null;
            Task task = tasks.get(0);
            int changed = jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='2',RESULT_DATE=COALESCE(NULLIF(VERIFY_BUSINESS_DATE,''),TASK_BUSI_DATE),BEGIN_DATETIME=? WHERE " + IDENTITY + " AND TASK_STATE='1'",
                now(), task.index(), task.date(), task.batch());
            if (changed > 1) throw new IllegalStateException("任务身份不唯一，领取已回滚");
            return changed == 1 ? task : null;
        });
    }
    public void fail(Task task, String reason) {
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4',TASK_RESULT='1',FTASK_REASON=?,END_DATETIME=? WHERE " + IDENTITY + " AND TASK_STATE='2'",
            reason, now(), task.index(), task.date(), task.batch());
    }
    public CompletionStatus completion(Task task) {
        List<CompletionStatus> rows=jdbc.query("SELECT TASK_STATE,TASK_RESULT,FILE1_ACOUNT,FILE2_ACOUNT,BCOMP_READ_MODE,FTASK_REASON FROM TSS_BCOMP_TASK_NEW WHERE " + IDENTITY,
            (rs,n) -> new CompletionStatus(1,rs.getString(1),rs.getString(2),nullableLong(rs,3),nullableLong(rs,4),rs.getString(5),rs.getString(6)),
            task.index(), task.date(), task.batch());
        if(rows.isEmpty()) return new CompletionStatus(0,null,null,null,null,null,null);
        if(rows.size()>1) return new CompletionStatus(rows.size(),null,null,null,null,null,null);
        return rows.get(0);
    }
    public void failIncompleteResult(Task task,String reason) {
        jdbc.update("UPDATE TSS_BCOMP_TASK_NEW SET TASK_STATE='4',TASK_RESULT='1',FTASK_REASON=?,END_DATETIME=? WHERE " + IDENTITY
                + " AND (TASK_STATE='2' OR (TASK_STATE='3' AND (FILE1_ACOUNT IS NULL OR FILE2_ACOUNT IS NULL)))",
            reason, now(), task.index(), task.date(), task.batch());
    }
    public SqlConfig sql(Task task) {
        Long origin=task.originDatabaseId(),destination=task.destinationDatabaseId();
        if((origin==null)!=(destination==null) || (origin!=null&&(origin<=0||destination<=0)))
            throw new IllegalStateException("TASK_DATABASE_CONTEXT_INVALID: 任务两侧连接快照不完整");
        Integer fields = jdbc.queryForObject("SELECT COUNT(*) FROM TSS_BCOMP_FIELD_NEW WHERE BCOMP_INDEX=?", Integer.class, task.index());
        if (fields == null || fields == 0) throw new IllegalStateException("核对字段配置为空");
        return jdbc.queryForObject("SELECT ORIG_DATABASE_ID,DEST_DATABASE_ID,ORIG_SQL,DEST_SQL FROM TSS_BCOMP_TABLE_SQL_NEW WHERE BCOMP_INDEX=?",
            (rs,n) -> new SqlConfig(origin==null?rs.getLong(1):origin,destination==null?rs.getLong(2):destination,rs.getString(3),rs.getString(4)), task.index());
    }
    public ConfigStore.Snapshot loadConfiguration() {
        return transaction.execute(status -> {
            Map<Long,String> names = new HashMap<>();
            jdbc.query("SELECT BCOMP_INDEX,BCOMP_NAME FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_TYPE='2'", (org.springframework.jdbc.core.RowCallbackHandler) rs -> names.put(rs.getLong(1), rs.getString(2)));
            Map<Long,Database> databases = new HashMap<>();
            jdbc.query("SELECT DATABASE_ID,DATABASE_URL,DATABASE_USER,DATABASE_PASSWORD,DATABASE_DRIVER,DATABASE_ENCRYPTION,DATABASE_GENERATERKEY FROM TSS_BCOMP_DATABASE_CONFIG_NEW",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> databases.put(rs.getLong(1),new Database(rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7))));
            return new ConfigStore.Snapshot(Map.copyOf(names),Map.copyOf(databases));
        });
    }
    private static Task task(ResultSet rs) throws SQLException {
        return new Task(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
            nullableLong(rs,6),rs.getString(7),nullableLong(rs,8),rs.getString(9));
    }
    private static Long nullableLong(ResultSet rs,int column) throws SQLException {
        long value=rs.getLong(column);return rs.wasNull()?null:value;
    }
    private static String now() { return LocalDateTime.now().format(TIME); }
    public record CompletionStatus(int rowCount,String taskState,String taskResult,Long file1Count,Long file2Count,
                                   String readMode,String existingReason) {
        public boolean complete() {
            return rowCount==1&&"3".equals(taskState)&&file1Count!=null&&file2Count!=null;
        }
        public String failureReason() {
            if(complete()) return null;
            if(rowCount==0) return "Spark结束后找不到对应任务记录";
            if(rowCount>1) return "Spark结束后任务身份不唯一：记录数="+rowCount;
            if(existingReason!=null&&!existingReason.isBlank()) return existingReason;
            return "Spark结束但任务结果不完整：TASK_STATE="+display(taskState)
                +", TASK_RESULT="+display(taskResult)
                +", FILE1_ACOUNT="+display(file1Count)
                +", FILE2_ACOUNT="+display(file2Count)
                +", BCOMP_READ_MODE="+display(readMode);
        }
        private static String display(Object value) { return value==null?"缺失":String.valueOf(value); }
    }
    public record SqlConfig(long oldId, long newId, String oldSql, String newSql) {}
}
