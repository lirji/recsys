package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendItem;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/** 使用独立 Redis 验证旧请求迟到、失效与故障恢复，不触碰共享数据。 */
@Testcontainers(disabledWithoutDocker = true)
class RecCacheRedisTest {
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static LettuceConnectionFactory factory;
    static StringRedisTemplate template;
    final RecEngineProperties props = new RecEngineProperties();
    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    @BeforeAll static void open() {
        var config = new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379));
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build();
        factory = new LettuceConnectionFactory(config, client);
        factory.afterPropertiesSet();
        factory.start();
        template = new StringRedisTemplate(factory);
    }

    @AfterAll static void close() {
        if (factory != null) factory.destroy();
    }

    /** 旧提示即使键仍有新写入也应过期，跨范围与长整数不串号，损坏时返回未知。 */
    @Test void recentClickScopeAndExpiry() {
        var source = new com.recsys.recengine.filter.ReplicaSeenItemsSource(template, "lag-test");
        long user = 43219L;
        String key = com.recsys.common.constant.RedisKeys.recentClicks("lag-test", user);
        template.opsForZSet().add(key, "1", 1);
        template.opsForZSet().add(key, Long.toString(Long.MAX_VALUE), System.currentTimeMillis());
        assertEquals(java.util.Set.of(Long.MAX_VALUE), source.recentClicks(user).orElseThrow());
        assertTrue(source.seenItems(user).isEmpty());
        assertTrue(source.generation(user).isEmpty());
        assertTrue(new com.recsys.recengine.filter.ReplicaSeenItemsSource(template, "other")
                .recentClicks(user).orElseThrow().isEmpty());
        assertTrue(new com.recsys.recengine.filter.ReplicaSeenItemsSource(template)
                .recentClicks(user).orElseThrow().isEmpty());
        template.opsForValue().set(key, "wrong-type");
        assertTrue(source.recentClicks(user).isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                new com.recsys.recengine.filter.ReplicaSeenItemsSource(template, "bad:scope"));
    }

    private static List<RecommendItem> items(int n) {
        return LongStream.rangeClosed(1,n).mapToObj(id ->
                new RecommendItem(id, .5, List.of("HOT"), "ok", "one-use")).toList();
    }

    @Test void newPageIsFreshAndOriginalFlightsNeverShareExposureIds() throws Exception {
        FeedbackCacheProbe.run(template);
    }
    @Test void projectionUpdatesMembersAndGenerationAtomically() {
        var source=new com.recsys.recengine.filter.ReplicaSeenItemsSource(template);
        long user=2007,item=Long.MAX_VALUE-2;
        var projection=new com.recsys.recengine.filter.seen.SeenProjectionService(null,null,template);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(projection,"enableGenerations",true);
        var decoded=new com.recsys.recengine.filter.seen.SeenMessageDecoder.Decoded("POSITIVE",null,user,item);
        assertTrue(source.generation(user).isEmpty());
        projection.applyRedis(decoded);
        var current=source.generation(user).orElseThrow();
        assertEquals(1,current.members());assertEquals(1,current.generation());
        for(int i=0;i<6;i++) projection.applyRedis(decoded);
        assertEquals(current,source.generation(user).orElseThrow());
        assertTrue(source.intersects(user,List.of(1L,item)).orElseThrow());
        assertFalse(source.intersects(user,List.of(1L,item-1,3L)).orElseThrow());
        var scope=new RecCache.Scope(user,"feed",3,null).freeze(current.keyPart(),java.util.Set.of());
        var cache=new RecCache(template,new ObjectMapper(),props,metrics);
        cache.put(scope,items(3),"before",current.changedMs());
        assertTrue(template.getExpire(scope.key())>0 && template.getExpire(scope.key())<=30);
        long t=System.nanoTime();
        projection.applyRedis(new com.recsys.recengine.filter.seen.SeenMessageDecoder.Decoded("POSITIVE",null,user,1));
        long applied=System.nanoTime();
        var updated=source.generation(user).orElseThrow();
        assertEquals(2,updated.generation());assertEquals(2,updated.members());
        assertTrue(source.intersects(user,List.of(1L)).orElseThrow());
        assertNull(cache.get(new RecCache.Scope(user,"feed",3,null).freeze(updated.keyPart(),java.util.Set.of())));
        System.out.println("FEEDBACK_REDIS applied_us="+(applied-t)/1000+" visible_after_us="+(System.nanoTime()-applied)/1000);
        String key=com.recsys.common.constant.RedisKeys.seenItems(user);
        var meta=com.recsys.common.constant.RedisKeys.seenGeneration(user);
        for(var entry:java.util.Map.of("generation","-2","members","02","epoch","abc","changed","1.5").entrySet()) {
            var original=template.opsForHash().get(meta,entry.getKey());
            template.opsForHash().put(meta,entry.getKey(),entry.getValue());
            assertTrue(source.generation(user).isEmpty());
            assertThrows(com.recsys.recengine.filter.seen.SeenRecord.Failure.class,()->projection.applyRedis(
                    new com.recsys.recengine.filter.seen.SeenMessageDecoder.Decoded("POSITIVE",null,user,9)));
            assertFalse(template.opsForSet().isMember(key,"9"));
            template.opsForHash().put(meta,entry.getKey(),original);
        }
        template.delete(key);
        assertTrue(source.generation(user).isEmpty());
        assertThrows(com.recsys.recengine.filter.seen.SeenRecord.Failure.class,()->projection.applyRedis(decoded));
        assertFalse(Boolean.TRUE.equals(template.hasKey(key)));
        template.opsForValue().set(key,"wrong-type");
        assertTrue(source.intersects(user,List.of(1L)).isEmpty());
        assertTrue(source.generation(user).isEmpty());
    }
    @Test void v3SeparatesLateWritesScopesAndVersions() {
        var cache = new RecCache(template, new ObjectMapper(), props, metrics);
        var original = new RecCache.Scope(82, "feed", 3, null);
        var old = original.freeze("a", java.util.Set.of(4L));
        var fresh = original.freeze("a", java.util.Set.of(5L, 4L));
        cache.put(fresh, items(3), "current");
        cache.put(old, items(3), "late");
        assertEquals("current", cache.get(original.freeze("a", java.util.Set.of(4L, 5L))).bucketTag());
        assertNull(cache.get(original.freeze("b", java.util.Set.of(4L, 5L))));
        assertNull(cache.get(original));
        assertTrue(template.getExpire(fresh.key()) > 0);
    }

    @Test void delayedWritesStayScoped() throws Exception {
        var cache = new RecCache(template, new ObjectMapper(), props, metrics);
        var small = new RecCache.Scope(7,"场:景",3,"v:1");
        var large = new RecCache.Scope(7,"场:景",10,"v:1");
        var current = new RecCache.Scope(7,"场:景",3,"v:2");
        var ready = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = pool.submit(() -> {
                ready.countDown();
                assertTrue(resume.await(10, TimeUnit.SECONDS));
                cache.put(small,items(3),"old");
                return true;
            });
            assertTrue(ready.await(10,TimeUnit.SECONDS));
            cache.put(current,items(3),"new");
            cache.put(large,items(10),"large");
            resume.countDown();
            old.get(10,TimeUnit.SECONDS);
        }
        assertEquals("new",cache.get(current).bucketTag());
        assertEquals("old",cache.get(small).bucketTag());
        assertEquals(10,cache.get(large).items().size());
        assertNull(cache.get(small).items().getFirst().exposureId());
        template.opsForValue().set(small.key(),template.opsForValue().get(large.key()));
        assertNull(cache.get(small));
        template.opsForValue().set(small.key(),"{");
        assertNull(cache.get(small));
        assertEquals(2,metrics.counter("recsys.recommend.result.cache.events","reason","invalid").count());
    }

    /** 记录现有 TTL 策略的竞态边界：正反馈已经可见，旧计算仍能写入同代结果。 */
    @Test void delayedWriteAfterPositiveFeedbackRemainsVisibleWithinTtl() throws Exception {
        var cache = new RecCache(template, new ObjectMapper(), props, metrics);
        var scope = new RecCache.Scope(81, "feed", 3, null);
        var source = new com.recsys.recengine.filter.ReplicaSeenItemsSource(template);
        var key = com.recsys.common.constant.RedisKeys.seenItems(81);
        var computed = new CountDownLatch(1);
        var feedback = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = pool.submit(() -> {
                var original = items(3);
                assertTrue(source.seenItems(81).isEmpty());
                computed.countDown();
                assertTrue(feedback.await(5, TimeUnit.SECONDS));
                cache.put(scope, original, "first");
                return true;
            });
            try {
                assertTrue(computed.await(5, TimeUnit.SECONDS));
                template.opsForSet().add(key, "1");
                assertTrue(source.seenItems(81).contains(1L));
                assertNull(cache.get(scope));
            } finally {
                feedback.countDown();
            }
            old.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1L, cache.get(scope).items().getFirst().itemId());
        assertTrue(template.getExpire(scope.key()) > 0);
        // 读源故障独立观察，不能作为有效的已看空集样本。
        template.opsForValue().set(key, "wrong-type");
        assertTrue(source.seenItems(81).isEmpty());
        assertEquals("wrong-type", template.opsForValue().get(key));
    }

    @Test void expiryAndUnavailableRedisDoNotBreakDelivery() throws Exception {
        var cache = new RecCache(template, new ObjectMapper(), props, metrics);
        var scope = new RecCache.Scope(9,"feed",3,null);
        cache.put(scope,items(2),"short");
        assertNull(cache.get(scope));
        props.getCache().setRecTtlSeconds(1);
        cache.put(scope,items(3),"old");
        assertNotNull(cache.get(scope));
        Thread.sleep(1200);
        assertNull(cache.get(scope));
        assertEquals(0,redis.execInContainer("redis-cli","CLIENT","PAUSE","2700","ALL").getExitCode());
        assertNull(cache.get(scope));
        assertDoesNotThrow(() -> cache.put(scope,items(3),"timeout"));
        assertEquals(1,metrics.counter("recsys.recommend.result.cache.events","reason","read_error").count());
        assertEquals(1,metrics.counter("recsys.recommend.result.cache.events","reason","write_error").count());
        Thread.sleep(1100);
        props.getCache().setRecTtlSeconds(300);
        cache.put(scope,items(3),"restored");
        assertEquals("restored",cache.get(scope).bucketTag());
    }
}
