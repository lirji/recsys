package com.recsys.recengine.filter;

import com.recsys.common.constant.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;

/**
 * 副本已看来源(P4):读 rec-engine 自有的 {@code seen:{user}} Redis Set 读模型(由 {@link SeenItemsConsumer}
 * 及独立LIVE/HISTORY入口构建),不再跨上下文直读 {@code user_behavior}(DB-per-service)。
 * 仅 {@code recsys.behavior.seen-source=replica} 时装配。fail-open:异常返回空集(不过滤)。
 *
 * <p>包含登记起点后实际成功消费的旧/在线/历史合法正反馈；未捕获、非法源、源漂移和保留缺口仍未知。
 * Redis丢集合不会由普通重启或lag=0补全；已知记录可受控RESTORE，不能据此声称全历史完整。
 */
@Component
@ConditionalOnProperty(name = "recsys.behavior.seen-source", havingValue = "replica")
public class ReplicaSeenItemsSource implements SeenItemsSource {

    private static final Logger log = LoggerFactory.getLogger(ReplicaSeenItemsSource.class);

    private final StringRedisTemplate redis;

    private final String recentScope;
    // 读写使用相同的 Redis 时钟。持续有新点击时也按成员时间淘汰，单次返回有界。
    private static final DefaultRedisScript<String> RECENT = new DefaultRedisScript<>("""
            local t=redis.call('TIME')
            local cutoff=t[1]*1000+math.floor(t[2]/1000)-tonumber(ARGV[1])
            local items=redis.call('ZREVRANGEBYSCORE',KEYS[1],'+inf','('..cutoff,'LIMIT',0,ARGV[2])
            return table.concat(items,',')
            """, String.class);

    /** 保留原来的纯副本构造方式。 */
    public ReplicaSeenItemsSource(StringRedisTemplate redis) {
        this(redis, "");
    }

    /** 仅显式配置范围时读取行为服务提交后的提示。 */
    @Autowired
    public ReplicaSeenItemsSource(StringRedisTemplate redis,
            @Value("${recsys.behavior.recent-click-scope:}") String recentScope) {
        this.redis = redis;
        if (!recentScope.isEmpty()) RedisKeys.requireRecentClickScope(recentScope);
        this.recentScope = recentScope;
    }

    /** 关闭时不改变已有反馈检查及缓存路径。 */
    @Override public boolean recentClicksEnabled() { return !recentScope.isEmpty(); }

    /** 提示集合单独读取，避免将尚未消费的点击误报为正式投影。 */
    @Override public Optional<Set<Long>> recentClicks(long userId) {
        if (recentScope.isEmpty()) return Optional.of(Set.of());
        try {
            String result = redis.execute(RECENT, List.of(RedisKeys.recentClicks(recentScope, userId)),
                    Long.toString(RedisKeys.RECENT_CLICK_TTL_MS), Integer.toString(RedisKeys.RECENT_CLICK_LIMIT));
            if (result == null) return Optional.empty();
            if (result.isEmpty()) return Optional.of(Set.of());
            var ids = new HashSet<Long>();
            for (String value : result.split(",", -1)) {
                long id = Long.parseLong(value);
                if (id < 1 || !Long.toString(id).equals(value)) return Optional.empty();
                ids.add(id);
            }
            return Optional.of(Set.copyOf(ids));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** 失败沿原fail-open；结果不携带历史完整性承诺。 */
    @Override
    public Set<Long> seenItems(long userId) {
        return read(userId, false).orElseGet(Set::of);
    }

    /** 只读取本批次命中，Redis 失败不得当成无已看。 */
    @Override public java.util.Optional<Boolean> intersects(long userId,java.util.List<Long> candidates) {
        return SeenRedis.intersects(redis,userId,candidates);
    }

    /** 已看集合及其代号必须在同一命令中核对。 */
    @Override public java.util.Optional<SeenGeneration> generation(long userId) {
        return SeenRedis.generation(redis,userId);
    }

    @Override public java.util.Optional<Set<Long>> snapshot(long userId) {
        return read(userId, true);
    }

    private java.util.Optional<Set<Long>> read(long userId, boolean strict) {
        try {
            Set<String> members = redis.opsForSet().members(RedisKeys.seenItems(userId));
            if (members == null) return java.util.Optional.empty();
            Set<Long> out = new HashSet<>(members.size());
            for (String m : members) {
                try {
                    out.add(Long.parseLong(m));
                } catch (NumberFormatException ignore) {
                    // 老接口保留干净成员；版本缓存必须旁路整份异常快照。
                    if (strict) return java.util.Optional.empty();
                }
            }
            return java.util.Optional.of(out);
        } catch (Exception e) {
            log.warn("已看查询失败，本次不过滤 type={}", e.getClass().getSimpleName());
            return java.util.Optional.empty();
        }
    }
}
