package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.result.FullArchiveCleanup;
import cn.sunline.tss.compare.result.LegacyDifferenceRetention;
import cn.sunline.tss.compare.result.DifferenceRetention;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionSynchronizationManager;
final class ResultHistoryCleanup {
    private ResultHistoryCleanup() {}

    static ResultCleanupSummary clean(JdbcTemplate jdbc,String cutoff,String fullArchiveCutoff) {
        if(!TransactionSynchronizationManager.isActualTransactionActive() || jdbc.getDataSource()==null
            || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("历史结果清理必须在调用方数据源事务内执行");
        }
        if(!DifferenceRetention.validTimestamp(cutoff) || !DifferenceRetention.validTimestamp(fullArchiveCutoff))throw new IllegalArgumentException("历史结果清理截止时间必须是有效的14位日期时间");

        // Acquire daily locks in the same order as archive cleanup and export, including newer replacements.
        stream(jdbc,"""
            SELECT r.BCOMP_INDEX,r.RESULT_DATE FROM TSS_BCOMP_RESULT_NEW r
            WHERE (r.PUBLISHED_AT<? AND r.FULL_ARCHIVE_VERSION=0) OR EXISTS (
                SELECT 1 FROM TSS_BCOMP_FULL_ARCHIVE_NEW a
                WHERE a.BCOMP_INDEX=r.BCOMP_INDEX AND a.RESULT_DATE=r.RESULT_DATE AND a.PUBLISHED_AT<?
            )
            ORDER BY r.BCOMP_INDEX,r.RESULT_DATE FOR UPDATE
            """,rs->{},cutoff,fullArchiveCutoff);
        long modernDetails=deleteChildren(jdbc,"TSS_BCOMP_DTL_NEW",cutoff);
        long patterns=deleteChildren(jdbc,"TSS_BCOMP_FIELD_DIFF_NEW",cutoff);
        long fields=deleteChildren(jdbc,"TSS_BCOMP_FIELD_COUNT_NEW",cutoff);
        long results=delete(jdbc,"DELETE FROM TSS_BCOMP_RESULT_NEW WHERE "+deletableDaily("TSS_BCOMP_RESULT_NEW"),cutoff);

        long legacyDetails=LegacyDifferenceRetention.clean(jdbc,cutoff);
        var full=FullArchiveCleanup.clean(jdbc,fullArchiveCutoff);
        return new ResultCleanupSummary(FullArchiveCleanup.RETENTION_DAYS,cutoff,results,Math.addExact(modernDetails,legacyDetails),
            patterns,fields,legacyDetails,full.deletedArchives(),full.deletedRecords(),fullArchiveCutoff);
    }

    private static long deleteChildren(JdbcTemplate jdbc,String table,String cutoff) {
        return delete(jdbc,"DELETE FROM "+table+" WHERE EXISTS (SELECT 1 FROM TSS_BCOMP_RESULT_NEW r"
            +" WHERE r.BCOMP_INDEX="+table+".BCOMP_INDEX AND r.RESULT_DATE="+table+".RESULT_DATE"
            +" AND "+deletableDaily("r")+")",cutoff);
    }

    private static String deletableDaily(String alias) {
        return alias+".PUBLISHED_AT<? AND "+alias+".FULL_ARCHIVE_VERSION=0";
    }

    private static void stream(JdbcTemplate jdbc,String sql,RowCallbackHandler handler,String... parameters) {
        jdbc.query(connection->{
            var statement=connection.prepareStatement(sql);
            statement.setFetchSize(256);
            for(int index=0;index<parameters.length;index++) statement.setString(index+1,parameters[index]);
            return statement;
        },handler);
    }

    private static long delete(JdbcTemplate jdbc,String sql,Object... parameters) {
        long affected=jdbc.execute(sql,(PreparedStatementCallback<Long>)statement->{
            for(int index=0;index<parameters.length;index++) statement.setObject(index+1,parameters[index]);
            return statement.executeLargeUpdate();
        });
        if(affected<0)throw new DataIntegrityViolationException("数据库未返回可靠的历史结果删除数量");
        return affected;
    }
}
