package com.recsys.ad;

import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 截止、预留与父调用传播均以单调钟验证，不依赖机器调度精度。 */
class AdDeadlineIT {
    @Test void oneBudgetAcrossQueueConnectionAndSql() {
        var settings=new AdProperties().getFeedCandidates();
        assertFalse(settings.isEnabled());
        var clock=new AtomicLong();
        var budget=AdDeadline.start(settings,Long.MAX_VALUE,clock::get);
        clock.addAndGet(MILLISECONDS.toNanos(120));
        assertEquals(MILLISECONDS.toNanos(380),budget.remainingNanos());
        clock.addAndGet(MILLISECONDS.toNanos(60));
        assertEquals(MILLISECONDS.toNanos(320),budget.remainingNanos());
        assertEquals(MILLISECONDS.toNanos(40),budget.remainingNanos(40));
        assertEquals(MILLISECONDS.toNanos(70),AdDeadline.start(settings,MILLISECONDS.toNanos(170),clock::get).remainingNanos());
        assertEquals(0,AdDeadline.start(settings,Long.MIN_VALUE,clock::get).remainingNanos());
    }

    @Test void nestedCallCannotExtendAndDropsLateResult() {
        var clock=new AtomicLong();
        var budget=AdDeadline.start(new AdProperties().getFeedCandidates(),100000001,clock::get);
        var late=assertThrows(CompletionException.class,()->budget.call(()->AdDeadline.remaining(Long.MAX_VALUE).call(()->{
            assertSame(budget,AdDeadline.current());
            return clock.incrementAndGet();
        })));
        assertInstanceOf(TimeoutException.class,late.getCause());
        assertNull(AdDeadline.current());
        assertThrows(CompletionException.class,()->budget.call(()->fail("截止后不得提交")));
    }

    private static com.recsys.common.ad.AdCandidate ad(com.recsys.common.ad.AdChannel channel,double score) {
        return new com.recsys.common.ad.AdCandidate(1,2,3,0,score,channel,1,1);
    }

    @Test void partialTimelyResultsSurviveAndLateWorkKeepsItsPermit() throws Exception {
        var config=new AdProperties.Lanes();
        config.setRouteMs(300);
        config.setQueueMs(250);
        var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var release=new CountDownLatch(1);
        var entered=new CountDownLatch(1);
        var exited=new CountDownLatch(1);
        var lane=new AdRecallLanes(config,metrics,null);
        var hot=ad(com.recsys.common.ad.AdChannel.HOT_AD,3);
        var keyword=ad(com.recsys.common.ad.AdChannel.KW_EXACT,2);
        var personal=AdRecallLanes.Route.PERSONAL;
        try {
            var answers=AdDeadline.remaining(TimeUnit.SECONDS.toNanos(3)).call(()->lane.collect(9,java.util.Map.of(
                    AdRecallLanes.Route.KEYWORD,()->java.util.List.of(keyword),
                    AdRecallLanes.Route.HOT,()->java.util.List.of(hot),
                    personal,()->{
                        entered.countDown();
                        try {release.await(4,TimeUnit.SECONDS);}
                        catch(InterruptedException ex){throw new AssertionError(ex);}
                        finally {exited.countDown();}
                        return java.util.List.of(ad(com.recsys.common.ad.AdChannel.U2A,9));
                    })));
            assertEquals(0,entered.getCount());
            assertEquals(java.util.List.of(ad(com.recsys.common.ad.AdChannel.KW_EXACT,3)),answers);
            var failure=assertThrows(CompletionException.class,()->AdDeadline.remaining(TimeUnit.SECONDS.toNanos(2))
                    .call(()->lane.collect(9,java.util.Map.of(personal,()->fail("底层尚未退出")))));
            assertInstanceOf(RejectedExecutionException.class,failure.getCause());
            assertEquals(1,metrics.get("recsys.ad.lane.request").tags("route","PERSONAL","status","timeout").counter().count());
            assertEquals(1,metrics.get("recsys.ad.lane.request").tags("route","PERSONAL","status","rejected").counter().count());
        } finally {
            release.countDown();
            lane.close();
        }
        assertEquals(0,exited.getCount());
        assertEquals(0,metrics.get("recsys.ad.lane.running").tag("route","PERSONAL").gauge().value());
    }

    @Test void interruptionAndDownstreamFailureAreNotAHealthyEmptySet() {
        var config=new AdProperties.Lanes();
        config.setQueueMs(500);
        var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try(var lane=new AdRecallLanes(config,metrics,null)) {
            var budget=AdDeadline.remaining(TimeUnit.SECONDS.toNanos(4));
            var route=AdRecallLanes.Route.HOT;
            assertTrue(budget.call(()->lane.collect(8,java.util.Map.of(route,java.util.List::of))).isEmpty());
            var error=assertThrows(CompletionException.class,()->budget.call(()->lane.collect(8,java.util.Map.of(
                    route,()->{throw new IllegalStateException("存储失败");}))));
            assertInstanceOf(IllegalStateException.class,error.getCause());
            Thread.currentThread().interrupt();
            try {
                assertThrows(CompletionException.class,()->budget.call(()->fail("中断后禁止提交")));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {Thread.interrupted();}
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"addb","derived"})
    void noPermitOrNoTimeNeverOpensThePool(String domain) throws Exception {
        try(var source=new com.zaxxer.hikari.HikariDataSource()) {
            source.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/unused");
            try(var reader=new AdReadPool(source,domain,1,100,new io.micrometer.core.instrument.simple.SimpleMeterRegistry())) {
                var mapper=com.recsys.ad.persistence.mapper.addb.PreparationMapper.class;
                assertThrows(CompletionException.class,()->AdDeadline.remaining(MILLISECONDS.toNanos(200))
                        .call(()->reader.read(mapper,m->m.now())));
                assertTrue(reader.permits.tryAcquire());
                assertThrows(RejectedExecutionException.class,()->AdDeadline.remaining(MILLISECONDS.toNanos(500))
                        .call(()->reader.read(mapper,m->m.now())));
                reader.permits.release();
                assertNull(reader.pool.getHikariPoolMXBean());
                assertEquals(1,reader.permits.availablePermits());
                assertEquals(30000,source.getConnectionTimeout());
                assertFalse(source.isReadOnly());
            }
        }
    }

    /** 锁存器代替堵塞的 Redis 客户端。用户超时只放弃等待，迟到结果不触发目录兜底。 */
    @Test void delayedKeywordCannotRestartSqlAfterDeadline() throws Exception {
        var config=new AdProperties.Lanes();
        config.setRouteMs(400);
        config.setQueueMs(350);
        var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var redis=org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var repo=org.mockito.Mockito.mock(AdRepository.class);
        var reads=org.mockito.Mockito.mock(AdCandidateReads.class);
        var arrival=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        org.mockito.Mockito.when(redis.opsForZSet()).thenAnswer(call->{
            arrival.countDown();
            assertTrue(release.await(4,TimeUnit.SECONDS));
            throw new IllegalStateException("Redis 已断开");
        });
        var service=new JdbcAdRecallService(repo,redis,new AdProperties());
        var bounded=new AdRecallLanes(config,metrics,reads);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"bounded",bounded);
        var query=new com.recsys.common.query.StructuredQuery("book","book",
                java.util.List.of(new com.recsys.common.query.TermWeight("book",1)),null,null,null);
        var context=new com.recsys.common.ad.AdRecallContext(query,9,3,java.util.List.of(com.recsys.common.ad.AdChannel.KW_EXACT));
        try {
            var failure=assertThrows(CompletionException.class,()->AdDeadline.remaining(TimeUnit.SECONDS.toNanos(2))
                    .call(()->service.recall(context)));
            assertInstanceOf(TimeoutException.class,failure.getCause());
            assertEquals(0,arrival.getCount());
        } finally {
            release.countDown();
            service.shutdown();
            bounded.close();
        }
        org.mockito.Mockito.verifyNoInteractions(repo,reads);
    }
}
