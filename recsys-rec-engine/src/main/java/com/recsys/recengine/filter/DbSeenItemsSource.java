package com.recsys.recengine.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.recsys.recengine.persistence.mapper.primary.EngineBehaviorMapper;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 默认已看来源:直读行为上下文的 {@code user_behavior} 表(与 P4 之前完全等价,回滚落点)。
 * {@code recsys.behavior.seen-source} 缺省或 = {@code db} 时生效。
 */
@Component
@ConditionalOnProperty(name = "recsys.behavior.seen-source", havingValue = "db", matchIfMissing = true)
public class DbSeenItemsSource implements SeenItemsSource {

    private static final Logger log = LoggerFactory.getLogger(DbSeenItemsSource.class);

    private final EngineBehaviorMapper mapper;

    /** 读取原主源，失败时继续沿用不过滤的降级策略。 */
    public DbSeenItemsSource(EngineBehaviorMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Set<Long> seenItems(long userId) {
        return snapshot(userId).orElseGet(Set::of);
    }

    /** 旧库与新库都可按候选求交。失败旁路缓存，不虚构已看状态。 */
    @Override public java.util.Optional<Boolean> intersects(long userId,List<Long> candidates) {
        if(candidates.isEmpty()) return java.util.Optional.of(false);
        try { return java.util.Optional.of(mapper.seenIntersection(userId,candidates)); }
        catch(RuntimeException unavailable) { return java.util.Optional.empty(); }
    }

    /** 缺表、损坏或不完整代都不得纳入缓存键。 */
    @Override public java.util.Optional<SeenGeneration> generation(long userId) {
        try { return java.util.Optional.ofNullable(mapper.seenGeneration(userId)); }
        catch(RuntimeException unavailable) { return java.util.Optional.empty(); }
    }

    @Override public java.util.Optional<Set<Long>> snapshot(long userId) {
        try {
            List<Long> ids = mapper.seenItems(userId);
            return java.util.Optional.of(new HashSet<>(ids));
        } catch (Exception e) {
            log.warn("已看查询失败(user_behavior),本次不过滤 user={}: {}", userId, e.getMessage());
            return java.util.Optional.empty();
        }
    }
}
