package cn.sunline.tss.compare.result;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;
import java.time.Clock;

@Configuration
@EnableScheduling
public class ResultRetention {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ResultRetention.class);
    private final DailyResultRepository repository;
    private final Clock clock;
    @Autowired
    public ResultRetention(DailyResultRepository repository) {
        this(repository,Clock.systemDefaultZone());
    }
    /** Kept for existing callers; the former configurable duration no longer controls retention. */
    public ResultRetention(DailyResultRepository repository,int ignoredDays) {
        this(repository);
    }
    public ResultRetention(DailyResultRepository repository,Clock clock) {
        this.repository=repository;this.clock=java.util.Objects.requireNonNull(clock);
    }
    @Scheduled(initialDelay=60000,fixedDelay=3600000)
    public void clean() {
        try {
            repository.removeFinishedStages();
        } catch(RuntimeException error) {
            log.warn("全量暂存清理延后，继续已发布明细保留期清理，异常类型={}",error.getClass().getSimpleName());
        }
        String cutoff=DifferenceRetention.cutoff(clock);
        try {
            repository.expireLegacy(cutoff);
        } catch(RuntimeException error) {
            log.warn("历史差异清理延后，继续已发布明细保留期清理，异常类型={}",error.getClass().getSimpleName());
        }
        // Bound each scheduled pass; remaining expired groups are handled next hour.
        for(int i=0;i<10 && repository.expire(cutoff)==100;i++) { }
    }
}
