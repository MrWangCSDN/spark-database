package cn.sunline.tss.compare.storage;

import java.sql.Connection;
import java.sql.SQLException;

/** Read-only diagnostics for the physical table selected by a configuration or a frozen archive. */
public record FullSampleStorageStatus(boolean full,String tableName,boolean ready,String message) {
    public static FullSampleStorageStatus inspect(Connection connection,long index,int version) {
        String name=FullSampleTables.recordTable(index,version);
        try {
            boolean ready;
            if(version==0) {
                try(var statement=connection.prepareStatement("SELECT DIFF_NO FROM "+name+" WHERE 1=0");
                    var rows=statement.executeQuery()) {
                    ready=rows.getMetaData().getColumnCount()==1;
                }
            } else {
                ready=FullSampleTables.ready(connection,index);
            }
            return new FullSampleStorageStatus(true,name,ready,ready?null:"全量差异表尚未就绪，请检查元数据库表结构");
        } catch(SQLException failure) {
            return new FullSampleStorageStatus(true,name,false,"无法验证全量差异表，请检查元数据库权限及表结构");
        }
    }
}
