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
}
