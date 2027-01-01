package com.recsys.ad;

import com.recsys.ad.billing.SandboxOwnerCondition;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;

/** 仅候选所有者额外启用。没有可分配的专用连接或下游等待过长时拒绝装配，禁止热改共享池。 */
@Configuration(proxyBeanMethods=false)
@Conditional(SandboxOwnerCondition.class)
@ConditionalOnProperty(name="recsys.ad.recall.lanes.enabled",havingValue="true")
public class AdExecutionConfiguration {
    @Bean(destroyMethod="close")
    public AdCandidateReads adCandidateReads(AdProperties properties, @Qualifier("adDbDataSource") DataSource ads,
            @Qualifier("derivedDbDataSource") DataSource derived, StringRedisTemplate redis, MeterRegistry metrics) throws Exception {
        var config=properties.getRecall().getLanes();
        int capacity=config.getConnections();
        if(config.getRouteMs()<=AdReadPool.ACQUIRE_MS || capacity<2 || capacity>64 || config.getSqlMs()<1 || config.getRedisMs()<1
                || properties.getFeedCandidates().getCapMs()<=AdReadPool.ACQUIRE_MS
                || !(redis.getConnectionFactory() instanceof LettuceConnectionFactory lettuce)
                || lettuce.getClientConfiguration().getCommandTimeout().isZero()
                || lettuce.getClientConfiguration().getCommandTimeout().isNegative()
                || lettuce.getClientConfiguration().getCommandTimeout().toMillis()>config.getRedisMs())
            throw new IllegalStateException("纯广告候选缺少专用连接配额或短 Redis 时限");
        return new AdCandidateReads(ads,derived,config,metrics);
    }

    /** 四路分池，先拒新并排空再释放下游。 */
    @Bean(destroyMethod="close")
    public AdRecallLanes adRecallLanes(AdProperties properties, MeterRegistry metrics, AdCandidateReads reads) {
        return new AdRecallLanes(properties.getRecall().getLanes(),metrics,reads);
    }
}
