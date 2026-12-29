package com.recsys.recengine.legacy;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.web.InternalServiceHttp;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.concurrent.*;

/** 独立发送线程与定长批次，停发不删除义务。请求线程永远不等行为库落地。 */
@Component
@ConditionalOnProperty(prefix="recsys.legacy-delivery",name={"enabled","relay"},havingValue="true")
public final class LegacyDeliveryWorker implements SmartLifecycle {
    private final LegacyDeliveryRelay relay;
    private final MeterRegistry metrics;
    private volatile ScheduledExecutorService worker;

    public LegacyDeliveryWorker(LegacyDeliveryStore store,AuthProperties auth,MeterRegistry metrics,
                                @Value("${recsys.legacy-delivery.behavior-url}") URI destination) {
        var http=new InternalServiceHttp(auth,destination,InternalServiceHttp.Channel.LEGACY_ACCEPT);
        this.relay=new LegacyDeliveryRelay(store,body->http.post(LegacyDelivery.ACCEPT,body,LegacyDelivery.Ack.class));
        this.metrics=metrics;
    }

    /** 多实例靠领取时跳过锁定记录分工，不需要分布式锁组件。 */
    @Override public synchronized void start() {
        if(isRunning()) return;
        worker=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("legacy-delivery-relay").factory());
        worker.scheduleWithFixedDelay(this::drain,0,300,TimeUnit.MILLISECONDS);
    }
    private void drain() {
        try {
            for(int i=0;i<32 && isRunning() && !Thread.currentThread().isInterrupted();i++) {
                var state=relay.relayOne();
                if(state==LegacyDeliveryRelay.State.EMPTY) break;
                metrics.counter("recsys.delivery.relay","outcome",state.name()).increment();
                if(state!=LegacyDeliveryRelay.State.PUBLISHED) break;
            }
        } catch(RuntimeException transientFailure) {
            metrics.counter("recsys.delivery.relay","outcome","UNAVAILABLE").increment();
        }
    }

    /** 关闭线程后迟到结果仍需通过数据库持有者校验。 */
    @Override public synchronized void stop() {
        if(worker!=null) worker.shutdownNow();
    }
    /** 运行状态只反映本实例的发送器。 */
    @Override public boolean isRunning() { return worker!=null && !worker.isShutdown(); }
}
