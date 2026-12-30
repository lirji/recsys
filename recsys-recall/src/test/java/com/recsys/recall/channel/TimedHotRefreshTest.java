package com.recsys.recall.channel;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 两次读跨过原 TTL，期间没有请求触发临期刷新。 */
class TimedHotRefreshTest {
    private static long deadline() { return System.nanoTime()+TimeUnit.SECONDS.toNanos(3); }

    @Test void refreshesAcrossRequestGapAndStopsWhenIdle() throws Exception {
        var config=new RecallProperties().getCacheBudget();
        config.setShareHot(true);
        config.setTimedRefresh(true);
        config.setRefreshAheadMs(550);
        var calls=new AtomicInteger();
        var first=List.of(new RecallItem(1L,1,RecallChannel.HOT));
        var next=List.of(new RecallItem(2L,1,RecallChannel.HOT));
        var refreshed=new CountDownLatch(1);
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(config,meters)) {
            assertEquals(first,budget.shared(5,List::of,()->{
                if (calls.incrementAndGet()==1) return first;
                assertTrue(Thread.currentThread().getName().startsWith("hot-database-"));
                try { Thread.sleep(100); } catch(InterruptedException e) { throw new AssertionError(e); }
                refreshed.countDown();
                return next;
            },deadline()));
            assertTrue(refreshed.await(900,TimeUnit.MILLISECONDS),"无请求时错过刷新窗口");
            Thread.sleep(600);
            assertEquals(2,calls.get(),"单次访问不能无限轮询");
            assertEquals(next,budget.shared(5,List::of,()->List.of(),deadline()));
        } finally { meters.close(); }
    }

    @Test void failedAlarmDoesNotRenewAndRedisTakesPriority() throws Exception {
        var config=new RecallProperties().getCacheBudget();
        config.setShareHot(true);
        config.setTimedRefresh(true);
        config.setSnapshotTtlMs(600);
        config.setRefreshAheadMs(400);
        var rows=List.of(new RecallItem(1L,1,RecallChannel.HOT));
        var redis=List.of(new RecallItem(9L,1,RecallChannel.HOT));
        var meters=new SimpleMeterRegistry();
        var calls=new AtomicInteger();
        try(var budget=new HotReadBudget(config,meters)) {
            assertEquals(rows,budget.shared(5,List::of,()->{
                if (calls.incrementAndGet()>1) throw new IllegalStateException();
                return rows;
            },deadline()));
            Thread.sleep(400);
            assertEquals(1,meters.get("recsys.recall.hot").tag("outcome","refresh_failed").counter().count());
            assertEquals(redis,budget.shared(5,()->redis,List::of,deadline()));
            assertEquals(rows,budget.shared(5,List::of,List::of,deadline()));
            Thread.sleep(300);
            assertTrue(budget.shared(5,List::of,List::of,deadline()).isEmpty());
            assertEquals(2,calls.get());
        } finally { meters.close(); }
    }

    @Test void closeCancelsOutstandingAlarm() throws Exception {
        var config=new RecallProperties().getCacheBudget();
        config.setTimedRefresh(true);
        var meters=new SimpleMeterRegistry();
        try {
            assertThrows(IllegalArgumentException.class,()->new HotReadBudget(config,meters));
            config.setShareHot(true);
            config.setRefreshAheadMs(700);
            var calls=new AtomicInteger();
            try(var budget=new HotReadBudget(config,meters)) {
                budget.shared(5,List::of,()->List.of(new RecallItem(1L,calls.incrementAndGet(),RecallChannel.HOT)),deadline());
            }
            Thread.sleep(400);
            assertEquals(1,calls.get());
        } finally { meters.close(); }
    }

    /** 活跃时请求可能紧邻定时任务。即使下一次访问迟到，也要在有效期内再刷新一代。 */
    @Test void activeDemandBridgesMissedTurnThenDrains() throws Exception {
        var config=new RecallProperties().getCacheBudget();
        config.setShareHot(true);
        config.setTimedRefresh(true);
        config.setRefreshAheadMs(500);
        var calls=new AtomicInteger();
        var rows=List.of(new RecallItem(1L,1,RecallChannel.HOT));
        var meters=new SimpleMeterRegistry();
        java.util.function.Supplier<List<RecallItem>> load=()->{ calls.incrementAndGet(); return rows; };
        try(var budget=new HotReadBudget(config,meters)) {
            assertEquals(rows,budget.shared(5,List::of,load,deadline()));
            Thread.sleep(250);
            assertEquals(rows,budget.shared(5,List::of,load,deadline()));
            Thread.sleep(1400);
            assertEquals(3,calls.get(),"两次访问后最多补两代，且必须停止");
            assertEquals(rows,budget.shared(5,List::of,List::of,deadline()));
        } finally { meters.close(); }
    }

    /** 命中恰好先于唤醒时，第一份额度立刻消耗。两次 400ms 间隔覆盖不了整个活跃周期。 */
    @Test void nearAlarmHitRetainsCoverageForAnActiveTtl() throws Exception {
        var config=new RecallProperties().getCacheBudget();
        config.setShareHot(true);
        config.setTimedRefresh(true);
        config.setRefreshAheadMs(600);
        var loads=new AtomicInteger();
        var rows=List.of(new RecallItem(2L,1,RecallChannel.HOT));
        var meters=new SimpleMeterRegistry();
        java.util.function.Supplier<List<RecallItem>> load=()->{ loads.incrementAndGet(); return rows; };
        try(var budget=new HotReadBudget(config,meters)) {
            assertEquals(rows,budget.shared(5,List::of,load,deadline()));
            Thread.sleep(300);
            assertEquals(rows,budget.shared(5,List::of,load,deadline()));
            Thread.sleep(1650);
            assertEquals(4,loads.get());
            assertEquals(rows,budget.shared(5,List::of,List::of,deadline()));
        } finally { meters.close(); }
    }
}
