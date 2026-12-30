package com.recsys.recall.channel;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

/** 只共享同一进程内同一固定榜单。用锁存验证等待超时不修改首个任务和其他结果。 */
class SharedHotReadTest {
    private static long deadline() { return System.nanoTime()+TimeUnit.SECONDS.toNanos(4); }

    @Test void emptyCatalogueDoesNotSurviveItsBatch() throws Exception {
        var settings=new RecallProperties().getCacheBudget();
        settings.setRedisWaitMs(1000);
        settings.setDatabaseWaitMs(1000);
        settings.setSnapshotTtlMs(1000);
        var expected=List.of(new RecallItem(10L,1.0,RecallChannel.HOT));
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(settings,meters)) {
            for(int i=0;i<20;i++) assertTrue(budget.shared(5,List::of,List::of,deadline()).isEmpty());
            assertEquals(expected,budget.shared(5,List::of,()->expected,deadline()));
            assertEquals(expected,budget.shared(5,List::of,List::of,deadline()));
            assertEquals(21,meters.counter("recsys.recall.hot","outcome","database_load").count());
        } finally { meters.close(); }
    }

    @Test void isolatesIoBoundsWaitAndReleasesBatchAfterFailure() throws Exception {
        var settings=new RecallProperties().getCacheBudget();
        settings.setRedisWaitMs(1000);
        settings.setDatabaseWaitMs(1000);
        var started=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        var calls=new AtomicInteger();
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(settings,meters);
            var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var expected=List.of(new RecallItem(8L,1.0,RecallChannel.HOT));
            Supplier<List<RecallItem>> redis=()->{
                calls.incrementAndGet();
                assertTrue(Thread.currentThread().getName().startsWith("hot-redis-"));
                started.countDown();
                try { assertTrue(resume.await(3,TimeUnit.SECONDS)); }
                catch(InterruptedException interrupted) { throw new IllegalStateException(interrupted); }
                return expected;
            };
            var first=pool.submit(()->budget.shared(5,redis,List::of,deadline()));
            try {
                assertTrue(started.await(2,TimeUnit.SECONDS));
                assertThrows(TimeoutException.class,()->budget.shared(5,redis,List::of,System.nanoTime()+2_000_000));
                assertThrows(RejectedExecutionException.class,()->budget.shared(1,redis,List::of,deadline()));
                var waiters=meters.counter("recsys.recall.hot","outcome","shared_wait");
                var joined=pool.submit(()->budget.shared(5,redis,List::of,deadline()));
                long limit=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(500);
                while (waiters.count()<2 && System.nanoTime()<limit) Thread.sleep(1);
                assertEquals(2,waiters.count());
                resume.countDown();
                assertEquals(expected,first.get(3,TimeUnit.SECONDS));
                assertEquals(expected,joined.get(3,TimeUnit.SECONDS));assertEquals(1,calls.get());
            } finally { resume.countDown(); }
            assertThrows(CompletionException.class,()->budget.shared(5,List::of,()->{
                throw new IllegalStateException("offline");
            },deadline()));
            assertEquals(expected,budget.shared(5,redis,List::of,deadline()));
            assertEquals(2,calls.get());
            assertThrows(TimeoutException.class,()->budget.shared(5,redis,List::of,System.nanoTime()-1));
            assertEquals(2,calls.get());
        } finally { meters.close(); }
    }

    /** 旧快照仍在有效期时，慢回源不能堵住读者或放大为多份并发查询。 */
    @Test void refreshBeforeExpiryDoesNotBlockOrDuplicate() throws Exception {
        var settings=new RecallProperties().getCacheBudget();
        settings.setShareHot(true);
        settings.setRefreshAheadMs(999);
        settings.setRedisWaitMs(1000);
        var first=List.of(new RecallItem(1L,1.0,RecallChannel.HOT));
        var next=List.of(new RecallItem(2L,1.0,RecallChannel.HOT));
        var began=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var calls=new AtomicInteger();
        Supplier<List<RecallItem>> slow=()->{
            calls.incrementAndGet();
            began.countDown();
            try { assertTrue(release.await(3,TimeUnit.SECONDS)); }
            catch(InterruptedException e) { throw new IllegalStateException(e); }
            return next;
        };
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(settings,meters)) {
            assertEquals(first,budget.shared(5,List::of,()->first,deadline()));
            Thread.sleep(10);
            try {
                assertEquals(first,budget.shared(5,List::of,slow,deadline()));
                assertTrue(began.await(500,TimeUnit.MILLISECONDS),"临期时未启动受限刷新");
                assertEquals(first,budget.shared(5,List::of,slow,deadline()));
                assertEquals(1,calls.get());
            } finally { release.countDown(); }
            var until=deadline();
            while(!next.equals(budget.shared(5,List::of,()->next,until))) {
                assertTrue(System.nanoTime()<until);
                Thread.sleep(2);
            }
            assertEquals(next,budget.shared(5,()->next,()->fail("Redis 已有榜单"),deadline()));
        } finally { meters.close(); }
    }

    /** 刷新失败既不能重复消耗本代回源额度，也不能续期旧快照。 */
    @Test void failedRefreshNeverExtendsLifetime() throws Exception {
        var settings=new RecallProperties().getCacheBudget();
        settings.setShareHot(true);
        settings.setSnapshotTtlMs(500);
        settings.setRefreshAheadMs(499);
        settings.setRedisWaitMs(1000);
        settings.setDatabaseWaitMs(1000);
        var rows=List.of(new RecallItem(3L,1.0,RecallChannel.HOT));
        var calls=new AtomicInteger();
        var failed=new CountDownLatch(1);
        Supplier<List<RecallItem>> offline=()->{
            calls.incrementAndGet();
            failed.countDown();
            throw new IllegalStateException("offline");
        };
        var meters=new SimpleMeterRegistry();
        try(var budget=new HotReadBudget(settings,meters)) {
            assertEquals(rows,budget.shared(5,List::of,()->rows,deadline()));
            Thread.sleep(10);
            assertEquals(rows,budget.shared(5,List::of,offline,deadline()));
            assertTrue(failed.await(1,TimeUnit.SECONDS));
            for(int i=0;i<4;i++) assertEquals(rows,budget.shared(5,List::of,offline,deadline()));
            assertEquals(1,calls.get());
            Thread.sleep(501);
            assertThrows(CompletionException.class,()->budget.shared(5,List::of,offline,deadline()));
            assertEquals(2,calls.get());
            assertTrue(budget.shared(5,List::of,List::of,deadline()).isEmpty());
        } finally { meters.close(); }
    }

    @Test void invalidRefreshWindowRejected() {
        var settings=new RecallProperties().getCacheBudget();
        var meters=new SimpleMeterRegistry();
        try {
            for(long value:List.of(-1L,settings.getSnapshotTtlMs())) {
                settings.setRefreshAheadMs(value);
                assertThrows(IllegalArgumentException.class,()->new HotReadBudget(settings,meters));
            }
        } finally { meters.close(); }
    }
}
