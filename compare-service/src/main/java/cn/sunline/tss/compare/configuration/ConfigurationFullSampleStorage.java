package cn.sunline.tss.compare.configuration;

import cn.sunline.tss.compare.api.ApiException;
import cn.sunline.tss.compare.storage.ArchiveStorageDiagnostics;
import cn.sunline.tss.compare.storage.FullSampleStorageStatus;
import cn.sunline.tss.compare.storage.FullSampleTables;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;

/** Application and Spark can prepare the same table independently of configuration/import transactions. */
final class ConfigurationFullSampleStorage {
    private static final Logger log=LoggerFactory.getLogger(ConfigurationFullSampleStorage.class);
    private final DataSource source;
    private final JdbcTemplate jdbc;

    ConfigurationFullSampleStorage(DataSource source) {
        this.source=source;
        this.jdbc=new JdbcTemplate(source);
    }

    FullSampleStorageStatus status(long index) {
        String stage = "READ_CONFIGURATION";
        try {
            var modes=jdbc.query("SELECT BCOMP_SAMPLE_LIMIT FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_INDEX=? AND BCOMP_TYPE='2'",
                (rs,n)->rs.getInt(1)==-1,index);
            if(modes.isEmpty())throw ApiException.notFound("CONFIGURATION_NOT_FOUND","核对配置不存在");
            if(!modes.get(0))return new FullSampleStorageStatus(false,null,false,null);
            stage = "INSPECT_TABLE";
            return jdbc.execute((ConnectionCallback<FullSampleStorageStatus>)connection->FullSampleStorageStatus.inspect(connection,index,1));
        } catch (DataAccessException failure) {
            log.warn("archiveStorageCheck component=service operation=status bcompIndex={} table={} result=ERROR stage={} {}",
                index, tableLabel(index), stage, ArchiveStorageDiagnostics.failure(null, failure));
            throw failure;
        }
    }

    String prepare(long index) {
        // An independent connection prevents implicit-commit DDL from committing an import or publication.
        String connectionInfo = "connection=unavailable";
        try(var connection=source.getConnection()) {
            try {
                FullSampleTables.ensure(connection,index);
            } catch (SQLException | IllegalArgumentException failure) {
                connectionInfo = ArchiveStorageDiagnostics.connectionInfo(connection);
                throw failure;
            }
            return null;
        } catch(SQLException | IllegalArgumentException failure) {
            log.warn("archiveStorageCheck component=service operation=prepare bcompIndex={} table={} result=ERROR {} {}",
                index, tableLabel(index), connectionInfo, ArchiveStorageDiagnostics.failure(null, failure));
            return "配置 "+index+" 的全量差异表尚未就绪，请检查元数据库建表权限及表结构";
        }
    }

    private static String tableLabel(long index) {
        return index > 0 ? FullSampleTables.tableName(index) : "unknown";
    }

    String prepareAll() {
        List<Long> indices;
        try {
            indices=jdbc.queryForList("SELECT BCOMP_INDEX FROM TSS_BCOMP_CONF_NEW WHERE BCOMP_TYPE='2' AND BCOMP_SAMPLE_LIMIT=-1 ORDER BY BCOMP_INDEX",Long.class);
        } catch(DataAccessException failure) {
            log.warn("archiveStorageCheck component=service operation=prepareAll result=ERROR stage=READ_CONFIGURATIONS {}",
                ArchiveStorageDiagnostics.failure(null, failure));
            return "全量差异表检查未完成，请检查元数据库连接";
        }
        int failures=0;
        String first=null;
        for(long index:indices) {
            String warning=prepare(index);
            if(warning!=null) {
                if(first==null)first=warning;
                failures++;
            }
        }
        return failures>1 ? first+"（共 "+failures+" 个配置未就绪）" : first;
    }
}
