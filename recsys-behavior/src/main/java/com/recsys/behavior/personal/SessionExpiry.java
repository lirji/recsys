package com.recsys.behavior.personal;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import java.time.Duration;

/** 清理与新会话受理开关独立，多实例使用数据库互斥领取，关闭采集不影响过期删除。 */
@Component
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.personal.sessions-enabled"},havingValue="true")
public final class SessionExpiry {
    private final ThreadPoolTaskScheduler worker=new ThreadPoolTaskScheduler();
    private final SessionEventService sessions;
    private final MeterRegistry metrics;

    public SessionExpiry(SessionEventService sessions,MeterRegistry metrics) {
        this.sessions=sessions;this.metrics=metrics;
    }
    /** 清理失败只报有限标签，下一批按到期条件继续。 */
    @PostConstruct public void start() {
        worker.setThreadNamePrefix("personal-session-expiry-");
        worker.setAwaitTerminationSeconds(6);
        worker.initialize();
        worker.scheduleWithFixedDelay(()->{
            try { metrics.counter("personal.session.expired").increment(sessions.expire()); }
            catch(RuntimeException failed) { metrics.counter("personal.session.expire.error").increment(); }
        },Duration.ofSeconds(10));
    }
    /** 进程停止不丢待清理记录。 */
    @PreDestroy public void stop() { worker.shutdown(); }
}
