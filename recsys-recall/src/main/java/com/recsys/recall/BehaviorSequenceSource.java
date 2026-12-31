package com.recsys.recall;

import com.recsys.common.constant.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * MIND 在线行为序列来源。Redis ZSet 的 score 与 DB 的 ts 都是事件时间，统一返回 oldest→newest。
 * DB 按 item 的最后一次正反馈去重，避免重复行为挤满短序列；Redis 故障透明回退 DB。
 */
@Component
public class BehaviorSequenceSource {

    private static final Logger timing = LoggerFactory.getLogger("recsys.recall.timing");
    private final RecallInputMapper mapper;
    private final ObjectProvider<StringRedisTemplate> redisProvider;

    public BehaviorSequenceSource(RecallInputMapper mapper,
                                  ObjectProvider<StringRedisTemplate> redisProvider) {
        this.mapper = mapper;
        this.redisProvider = redisProvider;
    }

    /** 离线与直接调用没有预取时限，仍尊重线程中断。 */
    public List<Long> sequence(long userId, int limit) {
        return sequence(userId, limit, () -> false);
    }

    /** 在线调用沿用提交时的绝对截止时间。Redis 驱动即使吞掉中断，晚返回也不能再占数据库连接。 */
    List<Long> sequence(long userId, int limit, BooleanSupplier expired) {
        int bounded = Math.max(1, limit);
        boolean debug = timing.isDebugEnabled();
        long start = debug ? System.nanoTime() : 0;
        long dbStart = 0;
        String cache = "disabled";
        String db = "not_needed";
        try {
            if (Thread.currentThread().isInterrupted() || expired.getAsBoolean()) {
                cache = "skipped";
                return List.of();
            }
            StringRedisTemplate redis = redisProvider.getIfAvailable();
            if (redis != null) {
                try {
                    Set<String> newestFirst = redis.opsForZSet()
                            .reverseRange(RedisKeys.userSeq(userId), 0, bounded - 1L);
                    cache = "miss";
                    if (newestFirst != null && !newestFirst.isEmpty()) {
                        List<Long> out = parse(newestFirst);
                        if (!out.isEmpty()) {
                            cache = "hit";
                            Collections.reverse(out);
                            return out;
                        }
                    }
                } catch (RuntimeException failure) {
                    cache = "failed";
                }
            }
            // 未命中、坏成员及快速故障仍允许回源。超时和中断不作重试，保留中断标志。
            if (Thread.currentThread().isInterrupted() || expired.getAsBoolean()) {
                db = Thread.currentThread().isInterrupted() ? "interrupted" : "expired";
                return List.of();
            }
            if (debug) dbStart = System.nanoTime();
            try {
                var result = List.copyOf(mapper.latestPositiveSequence(userId, bounded).reversed());
                db = result.isEmpty() ? "empty" : "hit";
                return result;
            } catch (RuntimeException failure) {
                db = "failed";
                return List.of();
            }
        } finally {
            if (debug) {
                long end = System.nanoTime();
                timing.debug("RECALL_SEQUENCE redis={} redisUs={} db={} dbUs={}", cache,
                        ((dbStart == 0 ? end : dbStart) - start) / 1000, db,
                        dbStart == 0 ? 0 : (end - dbStart) / 1000);
            }
        }
    }

    private static List<Long> parse(Set<String> members) {
        List<Long> out = new ArrayList<>(members.size());
        for (String member : members) {
            try {
                out.add(Long.parseLong(member));
            } catch (NumberFormatException ignore) {
                // 脏 Redis member 跳过。
            }
        }
        return out;
    }
}
