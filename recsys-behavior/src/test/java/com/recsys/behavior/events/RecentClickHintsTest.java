package com.recsys.behavior.events;

import com.recsys.behavior.BehaviorService;
import com.recsys.behavior.persistence.mapper.primary.BehaviorMapper;
import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.BehaviorEvent;
import com.recsys.common.experiment.ExposureAttribution;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 独立 PG 与 Redis 核验真实接受事务、缓存窗口、重试及故障隔离。 */
@Testcontainers
class RecentClickHintsTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> CACHE = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    BehaviorEventsFixture fixture;
    BehaviorService service;
    final String scope = UUID.randomUUID().toString();
    final String key = RedisKeys.recentClicks(scope, 7);

    @BeforeAll static void connect() {
        factory = new LettuceConnectionFactory(CACHE.getHost(), CACHE.getMappedPort(6379));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll static void disconnect() { if (factory != null) factory.destroy(); }

    @SuppressWarnings("unchecked")
    @BeforeEach void setup() throws Exception {
        fixture = new BehaviorEventsFixture(PG, true);
        service = new BehaviorService(fixture.sessions.getMapper(BehaviorMapper.class), mock(ObjectProvider.class),
                redis, fixture.metrics);
        service.configureReliableCapture(fixture.repo, new BehaviorEventConfiguration.Properties(true,false,false,null,null));
    }

    @Test void onlyFirstAttributedClickWritesHint() {
        fixture.impression("disabled");
        service.record(fixture.event(ActionType.CLICK, "disabled"));
        assertFalse(redis.hasKey(key));
        assertThrows(IllegalArgumentException.class, () -> service.configureRecentClicks("bad:scope"));
        service.configureRecentClicks(scope);
        service.record(fixture.event(ActionType.CLICK, "unknown"));
        service.record(new BehaviorEvent(7, 42, ActionType.IMPRESSION, 1, "home", "rank:b", 1, "first"));
        assertFalse(redis.hasKey(key));
        service.record(fixture.event(ActionType.CLICK, "first"));
        assertNotNull(redis.opsForZSet().score(key, "42"));
        long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(ttl > 0 && ttl <= RedisKeys.RECENT_CLICK_TTL_MS);
        // 重试不能刷新成员时间。模拟回查提示与已提交源行归属冲突，仍以原点击为准。
        redis.opsForZSet().add(key, "42", 1);
        service.record(fixture.event(ActionType.CLICK, "first"));
        assertEquals(1.0, redis.opsForZSet().score(key, "42"));
        redis.opsForValue().set(RedisKeys.exposure("first"), new ExposureAttribution(8, 42, "rank:b").encode());
        service.record(new BehaviorEvent(8, 42, ActionType.CLICK, 1, "home", null, 1, "first"));
        assertFalse(redis.hasKey(RedisKeys.recentClicks(scope, 8)));
        assertFalse(redis.hasKey(RedisKeys.seenItems(7)));
        assertFalse(redis.hasKey(RedisKeys.seenGeneration(7)));
    }

    @Test void boundedWindowPreservesLargeDecimalIds() {
        service.configureRecentClicks(scope);
        var set = redis.opsForZSet();
        set.add(key, "expired", 1);
        long now = System.currentTimeMillis();
        for (int i=1; i<=RedisKeys.RECENT_CLICK_LIMIT; i++) set.add(key, Integer.toString(i), now - 5000 + i);
        redis.opsForValue().set(RedisKeys.exposure("large"), new ExposureAttribution(7, Long.MAX_VALUE, "rank:b").encode());
        service.record(new BehaviorEvent(7, Long.MAX_VALUE, ActionType.CLICK, 1, "home", null, 1, "large"));
        assertEquals((long) RedisKeys.RECENT_CLICK_LIMIT, set.size(key));
        assertNull(set.score(key, "expired"));
        assertNull(set.score(key, "1"));
        assertNotNull(set.score(key, Long.toString(Long.MAX_VALUE)));
    }

    @Test void failedCaptureDoesNotWriteHint() {
        service.configureRecentClicks(scope);
        fixture.impression("rollback");
        fixture.jdbc.execute("ALTER TABLE behavior_event_outbox ADD CONSTRAINT reject_insert CHECK (false)");
        assertThrows(IllegalStateException.class, () -> service.record(fixture.event(ActionType.CLICK, "rollback")));
        assertEquals(1, fixture.count("user_behavior"));
        assertEquals(0, fixture.count("behavior_event_outbox"));
        assertFalse(redis.hasKey(key));
    }

    @Test void brokenCacheCannotUndoCommittedClick() {
        service.configureRecentClicks(scope);
        fixture.impression("broken");
        redis.opsForValue().set(key, "wrong-type");
        service.record(fixture.event(ActionType.CLICK, "broken"));
        assertEquals(2, fixture.count("user_behavior"));
        assertEquals(1, fixture.count("behavior_event_outbox"));
        assertEquals(1.0, fixture.metrics.get("recsys.behavior.recent_click.failures").counter().count());
    }
}
