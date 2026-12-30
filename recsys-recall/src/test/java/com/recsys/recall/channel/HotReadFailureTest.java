package com.recsys.recall.channel;

import com.recsys.recall.RecallProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 用受控任务区分客户端执行异常、调用方等待超时和执行器拒绝。 */
class HotReadFailureTest {
    @Test void exceptionsDoNotExposeDependencyText() {
        var config = new RecallProperties().getCacheBudget();
        config.setRedisWaitMs(1000);
        var meters = new SimpleMeterRegistry();
        try (var budget = new HotReadBudget(config, meters)) {
            budget.read(1, () -> { throw new IllegalStateException("private"); }, List::of);
            assertEquals(1, meters.get("recsys.recall.hot.failure").tag("reason", "execution_error").counter().count());
            assertEquals(1, meters.get("recsys.recall.hot").tag("outcome", "redis_unavailable").counter().count());
        } finally { meters.close(); }
    }

    @Test void rejectionAndTimeoutAreCountedSeparately() throws Exception {
        var config = new RecallProperties().getCacheBudget();
        config.setRedisWaitMs(1000);
        config.setRedisThreads(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var meters = new SimpleMeterRegistry();
        try (var budget = new HotReadBudget(config, meters);
             var caller = Executors.newSingleThreadExecutor()) {
            var first = caller.submit(() -> budget.read(1, () -> {
                entered.countDown();
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                return List.of();
            }, List::of));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                budget.read(1, List::of, List::of);
                first.get(3, TimeUnit.SECONDS);
                assertEquals(1, meters.get("recsys.recall.hot.failure").tag("reason", "rejected").counter().count());
                assertEquals(1, meters.get("recsys.recall.hot.failure").tag("reason", "wait_timeout").counter().count());
                assertEquals(2, meters.get("recsys.recall.hot").tag("outcome", "redis_unavailable").counter().count());
            } finally {
                release.countDown();
            }
        } finally { meters.close(); }
    }

    /** 数据库已开始执行但迟迟不返回时，首读者和等待者都应明确得到超时。 */
    @Test void databaseTimeoutIsSharedAndClassified() throws Exception {
        var settings=new RecallProperties().getCacheBudget();
        settings.setDatabaseWaitMs(700);
        settings.setRedisWaitMs(1000);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(settings,meters);var pool=Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Void> reader=()->{
                assertThrows(java.util.concurrent.TimeoutException.class,()->budget.shared(1,List::of,()->{
                    entered.countDown();
                    try { release.await(4,TimeUnit.SECONDS); }
                    catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                    return List.of();
                },System.nanoTime()+TimeUnit.SECONDS.toNanos(3)));
                return null;
            };
            var first=pool.submit(reader);
            try {
                assertTrue(entered.await(2,TimeUnit.SECONDS));
                var second=pool.submit(reader);
                first.get(3,TimeUnit.SECONDS);
                second.get(3,TimeUnit.SECONDS);
                assertEquals(1,meters.get("recsys.recall.hot.failure").tags("source","database","reason","wait_timeout").counter().count());
                assertEquals(1,meters.get("recsys.recall.hot").tag("outcome","shared_wait").counter().count());
            } finally { release.countDown(); }
        } finally { meters.close(); }
    }
}
