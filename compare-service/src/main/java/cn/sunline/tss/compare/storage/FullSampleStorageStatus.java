package cn.sunline.tss.compare.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;

/** Read-only diagnostics for the physical table selected by a configuration or a frozen archive. */
public record FullSampleStorageStatus(boolean full,String tableName,boolean ready,String message) {
    private static final Logger log = LoggerFactory.getLogger(FullSampleStorageStatus.class);

    public static FullSampleStorageStatus inspect(Connection connection,long index,int version) {
        String name=FullSampleTables.recordTable(index,version);
        try {
            boolean ready;
            String reason;
            if(version==0) {
                try(var statement=connection.prepareStatement("SELECT DIFF_NO FROM "+name+" WHERE 1=0");
                    var rows=statement.executeQuery()) {
                    ready=rows.getMetaData().getColumnCount()==1;
                }
                reason = "LEGACY_RECORD_COLUMN";
            } else {
                var readiness = FullSampleTables.readiness(connection, index);
                ready = readiness == FullSampleTables.Readiness.READY;
                reason = readiness.name();
            }
            if (!ready) {
                log.warn("archiveStorageCheck component=service operation=status bcompIndex={} table={} result=UNREADY reason={}",
                    index, name, reason);
            } else {
                log.debug("archiveStorageCheck component=service operation=status bcompIndex={} table={} result=READY", index, name);
            }
            return new FullSampleStorageStatus(true,name,ready,ready?null:"全量差异表尚未就绪，请检查元数据库表结构");
        } catch(SQLException failure) {
            log.warn("archiveStorageCheck component=service operation=status bcompIndex={} table={} result=ERROR {}",
                index, name, ArchiveStorageDiagnostics.failure(connection, failure));
            return new FullSampleStorageStatus(true,name,false,"无法验证全量差异表，请检查元数据库权限及表结构");
        }
    }
}
