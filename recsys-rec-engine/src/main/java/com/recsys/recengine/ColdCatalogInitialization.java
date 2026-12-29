package com.recsys.recengine;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.recall.RecallProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

/** 启动目录门槛。只查目录，避免线上召回兜底把依赖异常转成空目录。 */
@Component("coldCatalogReadiness")
final class ColdCatalogInitialization implements SmartInitializingSingleton, HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(ColdCatalogInitialization.class);
    private final ItemCatalogReader catalog;
    private final RecallProperties props;
    private final boolean enabled;
    private final boolean required;
    private volatile Thread worker;
    private volatile State state = State.PENDING;
    private volatile long lastAttempt;

    private enum State { PENDING, READY, EMPTY, UNAVAILABLE, TIMEOUT }

    ColdCatalogInitialization(ItemCatalogReader catalog, RecallProperties props,
                              @Value("${recsys.recall.initialize-catalog:false}") boolean enabled,
                              @Value("${recsys.recall.require-catalog:false}") boolean required) {
        this.catalog = catalog;
        this.props = props;
        this.enabled = enabled || required;
        this.required = required;
    }

    /** 首次接流前预读。可选模式只记录一次，不影响空库启动。 */
    @Override
    public void afterSingletonsInstantiated() {
        if (enabled) initialize(5000);
    }

    synchronized void initialize(long timeoutMs) {
        if (worker != null && worker.isAlive()) return;
        lastAttempt = System.nanoTime();
        var result = new FutureTask<>(() -> {
            var quota = props.getQuota();
            if (quota.getColdPerCategory() <= 0 || quota.getCold() <= 0) return State.UNAVAILABLE;
            var rows = catalog.coldStartByCategory(quota.getColdPerCategory(), quota.getCold());
            return rows.isEmpty() ? State.EMPTY : State.READY;
        });
        // 驱动可能忽略中断。实际退出前禁止再启动读取，迟到结果不能覆盖超时。
        worker = Thread.ofVirtual().name("cold-catalog-initialization").start(result);
        try {
            state = result.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("冷启动目录初始化中断", interrupted);
        } catch (java.util.concurrent.TimeoutException timeout) {
            result.cancel(true);
            state = State.TIMEOUT;
        } catch (java.util.concurrent.ExecutionException failure) {
            state = State.UNAVAILABLE;
        }
        log.info("冷启动目录初始化 state={} elapsedMs={}", state,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastAttempt));
    }

    // 多个探针同时触发时，在锁内复核是否仍需要读取。
    private synchronized void retry() {
        if (state != State.READY && System.nanoTime() - lastAttempt >= TimeUnit.SECONDS.toNanos(30)) {
            initialize(5000);
        }
    }

    /** 强制模式下仅失败时重查，探针立即返回。第一次成功后结束启动检查。 */
    @Override
    public Health health() {
        if (!enabled) return Health.up().withDetail("catalog", "DISABLED").build();
        State snapshot = state;
        if (required && snapshot != State.READY) {
            if (snapshot != State.PENDING && !worker.isAlive()
                    && System.nanoTime() - lastAttempt >= TimeUnit.SECONDS.toNanos(30)) {
                Thread.startVirtualThread(this::retry);
            }
            return Health.outOfService().withDetail("catalog", snapshot.name()).build();
        }
        return Health.up().withDetail("catalog", snapshot.name()).build();
    }
}
