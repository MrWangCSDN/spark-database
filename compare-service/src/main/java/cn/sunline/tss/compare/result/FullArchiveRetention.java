package cn.sunline.tss.compare.result;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;

@Component
public class FullArchiveRetention {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public FullArchiveRetention(DataSource source) {
        jdbc=new JdbcTemplate(source);
        transaction=new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @Scheduled(initialDelay=60000,fixedDelay=3600000)
    public void clean() {
        String cutoff=FullArchiveCleanup.cutoff(Clock.systemDefaultZone());
        for(int batch=0;batch<10;batch++) {
            boolean hasMore=Boolean.TRUE.equals(transaction.execute(status->FullArchiveCleanup.cleanBatch(jdbc,cutoff)));
            if(!hasMore) return;
        }
    }
}
