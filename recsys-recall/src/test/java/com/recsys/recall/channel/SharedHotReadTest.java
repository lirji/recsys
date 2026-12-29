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
}
