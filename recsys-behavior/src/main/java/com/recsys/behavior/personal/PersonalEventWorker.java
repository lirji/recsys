package com.recsys.behavior.personal;

import com.recsys.behavior.events.BehaviorEventConfiguration;
import com.recsys.behavior.persistence.mapper.primary.PersonalOutboxMapper;
import com.recsys.common.personal.PersonalStreams;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import java.time.Duration;

/** 独立开关允许停新写后继续排空。每个实例只领取已配置的单一范围和流量类别。 */
@Component
@ConditionalOnProperty(name="recsys.personal.relay",havingValue="true")
public final class PersonalEventWorker {
    private final ThreadPoolTaskScheduler scheduler=new ThreadPoolTaskScheduler();
    private final PersonalEventRelay relay;
    private final KafkaProducer<String,String> producer;
    private final MeterRegistry metrics;

    public PersonalEventWorker(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,
                               @Value("${recsys.integration.scope}") String scope,
                               @Value("${recsys.personal.verified:false}") boolean verified,
                               MeterRegistry metrics,Environment environment) {
        var lane=new PersonalOutboxMapper.Lane(scope,PersonalStreams.traffic(verified));
        PersonalStreams.topic(PersonalStreams.VISIBLE,lane.traffic(),scope);
        var sql=sessions.getMapper(PersonalOutboxMapper.class);
        this.metrics=metrics;
        producer=new KafkaProducer<>(BehaviorEventConfiguration.producerProperties(environment));
        relay=new PersonalEventRelay(sql,lane,producer);
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("personal-outbox-");
        scheduler.setAwaitTerminationSeconds(10);
    }

    /** 单线程、有界批次，不让批处理占用请求线程或公共调度器。 */
    @PostConstruct public void start() {
        try {
            scheduler.initialize();
            scheduler.scheduleWithFixedDelay(this::drain,Duration.ofMillis(500));
        } catch(RuntimeException failed) { close();throw failed; }
    }

    private void drain() {
        try {
            for(int i=0;i<20;i++) {
                var result=relay.relayOne();
                if(result==PersonalEventRelay.Result.EMPTY || result==PersonalEventRelay.Result.STOPPING) break;
                metrics.counter("personal.outbox","result",result.name()).increment();
            }
        } catch(RuntimeException unreachable) {
            metrics.counter("personal.outbox","result","UNAVAILABLE").increment();
        }
    }

    /** 中断留下的未决发送由到期租约恢复。 */
    @PreDestroy public void close() {
        scheduler.shutdown();
        producer.close(Duration.ofSeconds(2));
    }
}
