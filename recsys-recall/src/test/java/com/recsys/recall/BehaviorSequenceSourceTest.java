package com.recsys.recall;

import com.recsys.common.constant.RedisKeys;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 控制 Redis 返回瞬间的预算，不用睡眠或宿主机负载复现超时。 */
class BehaviorSequenceSourceTest {
    private final RecallInputMapper db = mock(RecallInputMapper.class);
    private final AtomicBoolean expired = new AtomicBoolean();
    private ZSetOperations<String, String> zset;
    private BehaviorSequenceSource source;

    @BeforeEach @SuppressWarnings("unchecked")
    void setup() {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        var redis = mock(StringRedisTemplate.class);
        zset = mock(ZSetOperations.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        when(redis.opsForZSet()).thenReturn(zset);
        source = new BehaviorSequenceSource(db, provider);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void lateMissOrFailureDoesNotStartAnotherRead(boolean failure) {
        when(zset.reverseRange(RedisKeys.userSeq(7), 0, 1)).thenAnswer(call -> {
            expired.set(true);
            if (failure) throw new IllegalStateException("cache");
            return Set.of();
        });
        assertTrue(source.sequence(7, 2, expired::get).isEmpty());
        assertTrue(expired.get());
        verifyNoInteractions(db);
    }

    @Test void interruptedCacheReadDoesNotRetryOrClearTheFlag() {
        when(zset.reverseRange(RedisKeys.userSeq(7), 0, 1)).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("cancelled");
        });
        try {
            assertTrue(source.sequence(7, 2, expired::get).isEmpty());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(db);
    }

    @Test void aFastCacheFailureStillFallsBackOnceAndKeepsEventOrder() {
        when(zset.reverseRange(RedisKeys.userSeq(7), 0, 1)).thenThrow(new IllegalStateException("cache"));
        when(db.latestPositiveSequence(7, 2)).thenReturn(List.of(11L, 9L));
        assertEquals(List.of(9L, 11L), source.sequence(7, 2, expired::get));
        verify(db).latestPositiveSequence(7, 2);
        verifyNoMoreInteractions(db);
    }

    @Test void expiredBeforeStartSkipsBothSources() {
        assertTrue(source.sequence(7, 2, () -> true).isEmpty());
        verifyNoInteractions(zset, db);
    }
}
