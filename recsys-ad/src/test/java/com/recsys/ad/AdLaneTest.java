package com.recsys.ad;

import com.recsys.common.ad.*;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdLaneTest {
    @Test void lateUserQueryDoesNotBlockHotOrReleaseItsSlot() throws Exception {
        var repo = mock(AdRepository.class);
        var config = new AdProperties();
        config.getRecall().setTimeoutMs(300);
        var service = new JdbcAdRecallService(repo, mock(StringRedisTemplate.class), config);
        var release = new CountDownLatch(1);
        var hot = new AdCandidate(1, 2, 3, 0, 1, AdChannel.HOT_AD, 1, 1);
        when(repo.hot(anyInt())).thenReturn(List.of(hot));
        when(repo.u2a(eq(1L), anyInt())).thenAnswer(call -> {
            release.await(8, TimeUnit.SECONDS);
            return List.of();
        });
        var request = new AdRecallContext(null, 1, 10, List.of());
        try {
            assertTimeout(java.time.Duration.ofSeconds(3), () -> {
                assertEquals(List.of(hot), service.recall(request));
                assertEquals(List.of(hot), service.recall(request));
            });
            verify(repo, times(1)).u2a(eq(1L), anyInt());
        } finally {
            release.countDown();
            service.shutdown();
        }
        assertTrue(service.recall(request).isEmpty());
    }

    @Test void rejectBeforeDispatchAndDrainExistingWork() throws Exception {
        var release = new CountDownLatch(1);
        var lane = new AdLane("test", 1, 0);
        try {
            var result = lane.submit(1, () -> {
                try { return release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { return false; }
            });
            assertThrows(RejectedExecutionException.class, () -> lane.submit(1, () -> true));
            assertThrows(RejectedExecutionException.class, () -> lane.submit(2, () -> true));
            lane.close();
            release.countDown();
            assertTrue(result.get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            lane.close();
        }
    }

    private static boolean waitFor(CountDownLatch release) {
        try {return release.await(5,TimeUnit.SECONDS);}
        catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
    }

    /** 取消一个未开始的请求必须同时回收排队位置和主体资格。旧实现跳过了供应函数的 finally。 */
    @Test void cancelledQueuedWorkFreesQueueAndUserExactlyOnce() throws Exception {
        var release=new CountDownLatch(1);
        var started=new CountDownLatch(1);
        try(var lane=new AdLane("ad-cancel",1,1)) {
            var first=lane.submit(1,()->{started.countDown();return waitFor(release);});
            assertTrue(waitFor(started));
            var queued=lane.submit(2,()->fail("取消后不得开跑"));
            assertThrows(RejectedExecutionException.class,()->lane.submit(3,()->0));
            assertTrue(queued.cancel(false));
            var replacement=lane.submit(2,()->42);
            queued.cancel(true);
            release.countDown();
            assertTrue(first.get(2,TimeUnit.SECONDS));
            assertEquals(42,replacement.get(2,TimeUnit.SECONDS));
            assertEquals(3,lane.submit(3,()->3).get(2,TimeUnit.SECONDS));
        } finally {release.countDown();}
    }

    /** 取消只停止等待，在途用户必须等执行体真正退出。关池不丢弃已接收的独立工作。 */
    @Test void runningCancellationCannotReleaseEarlyAndShutdownDrains() throws Exception {
        var release=new CountDownLatch(1);
        var started=new CountDownLatch(1);
        var lane=new AdLane("ad-drain",1,2);
        try {
            var first=lane.submit(4,()->{started.countDown();return waitFor(release);});
            assertTrue(waitFor(started));
            assertTrue(first.cancel(true));
            assertThrows(RejectedExecutionException.class,()->lane.submit(4,()->0));
            var next=lane.submit(5,Thread::currentThread);
            var queued=lane.submit(6,()->fail("已取消"));
            lane.close();
            assertTrue(queued.cancel(false));
            assertThrows(RejectedExecutionException.class,()->lane.submit(7,()->0));
            release.countDown();
            var worker=next.get(2,TimeUnit.SECONDS);
            worker.join(2000);
            assertFalse(worker.isAlive());
        } finally {release.countDown();lane.close();}
    }

    @Test void failureRestoresTraceAndAllowsSameUser() throws Exception {
        var previous=MDC.getCopyOfContextMap();
        try(var lane=new AdLane("ad-trace",1,1)) {
            MDC.put("trace","original");
            var error=lane.submit(8,()->{
                assertEquals("original",MDC.get("trace"));
                MDC.put("trace","worker");
                throw new IllegalStateException("失败");
            });
            MDC.clear();
            var failure=assertThrows(ExecutionException.class,()->error.get(2,TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class,failure.getCause());
            assertNull(lane.submit(8,()->MDC.get("trace")).get(2,TimeUnit.SECONDS));
        } finally {
            if(previous==null) MDC.clear(); else MDC.setContextMap(previous);
        }
    }
}
