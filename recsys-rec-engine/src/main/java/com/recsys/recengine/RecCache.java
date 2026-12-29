package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendItem;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/** 推荐结果缓存只保存满额候选和原分桶。交付身份必须由每次请求独立生成。 */
@Component
public class RecCache {
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final RecEngineProperties props;
    private final MeterRegistry metrics;

    public RecCache(StringRedisTemplate redis, ObjectMapper mapper, RecEngineProperties props, MeterRegistry metrics) {
        this.redis = redis;
        this.mapper = mapper;
        this.props = props;
        this.metrics = metrics;
    }

    /** 冻结的请求维度同时用于 Redis 定位和载荷复核。 */
    public record Scope(long userId, String scene, int size, String version) {
        String key() {
            return RedisKeys.recommendResult(userId, scene, size, version);
        }
    }

    /** 空字符串表示未参与分桶，与缺失的分桶字段区分。 */
    public record CacheEntry(List<RecommendItem> items, String bucketTag) {}
    private record Envelope(int schema, Scope scope, CacheEntry entry) {}

    private static boolean valid(Scope scope, CacheEntry entry) {
        return entry != null && entry.bucketTag() != null && entry.items() != null
                && entry.items().size() == scope.size()
                && entry.items().stream().allMatch(i -> i != null && i.exposureId() == null
                    && i.itemId() > 0 && Double.isFinite(i.score()) && i.recallFrom() != null)
                && entry.items().stream().map(RecommendItem::itemId).distinct().count() == scope.size();
    }

    /** 不接受旧格式、截短、串键或带交付身份的载荷。异常不阻断回源。 */
    public CacheEntry get(Scope scope) {
        try {
            String json = redis.opsForValue().get(scope.key());
            if (json == null) return null;
            Envelope value = mapper.readValue(json, Envelope.class);
            if (value != null && value.schema() == 2 && scope.equals(value.scope()) && valid(scope, value.entry())) {
                return value.entry();
            }
            event("invalid");
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            event("invalid");
        } catch (RuntimeException unavailable) {
            event("read_error");
        }
        return null;
    }

    /** 单次写入并设置过期，不续期，不在失败时删除并发请求的结果。 */
    public void put(Scope scope, List<RecommendItem> items, String bucketTag) {
        try {
            var entry = new CacheEntry(items.stream().map(i -> i.withExposureId(null)).toList(), bucketTag);
            if (!valid(scope, entry)) return;
            redis.opsForValue().set(scope.key(), mapper.writeValueAsString(new Envelope(2, scope, entry)),
                    Duration.ofSeconds(props.getCache().getRecTtlSeconds()));
        } catch (Exception unavailable) {
            event("write_error");
        }
    }

    private void event(String reason) {
        metrics.counter("recsys.recommend.result.cache.events", "reason", reason).increment();
    }
}
