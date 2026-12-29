package com.recsys.recengine;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.recall.channel.ColdStartRecaller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 可选启动对照。仅触发冷启动目录读取，不进入用户画像、分桶、交付或结果缓存。 */
@Component
@ConditionalOnProperty(name = "recsys.recall.initialize-catalog", havingValue = "true")
final class ColdCatalogInitialization implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(ColdCatalogInitialization.class);
    private final ColdStartRecaller cold;

    ColdCatalogInitialization(ColdStartRecaller cold) {
        this.cold = cold;
    }

    /** 在生命周期组件注册接流前最多执行一次。空目录允许启动，不把此次读取充当可用性证明。 */
    @Override
    public void afterSingletonsInstantiated() {
        initialize(5000);
    }

    void initialize(long timeoutMs) {
        long start = System.nanoTime();
        // COLD 只按配置配额读取目录，0 不代表业务用户。调用具体通道避免其他路径产生额外请求。
        var task = new FutureTask<>(() -> cold.recall(
                new RecallContext(0, 200, "feed", List.of(RecallChannel.COLD), Map.of())).size());
        Thread.ofVirtual().name("cold-catalog-initialization").start(task);
        try {
            int count = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            log.info("冷启动目录初始化 candidates={} elapsedMs={}", count,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("冷启动目录初始化中断", interrupted);
        } catch (TimeoutException | ExecutionException failure) {
            task.cancel(true);
            log.warn("冷启动目录初始化未完成 type={}", failure.getClass().getSimpleName());
        }
    }
}
