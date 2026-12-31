package com.recsys.recengine.filter;

import java.util.Set;

/**
 * 已正反馈物品来源(P4):把"已看过滤"读的来源与实现解耦。
 *
 * <p>两种来源,由 {@code recsys.behavior.seen-source} 选择、可一键回滚:
 * <ul>
 *   <li>{@code db}(默认):{@link DbSeenItemsSource} 直读行为上下文的 {@code user_behavior} 表(今日行为)。</li>
 *   <li>{@code replica}:{@link ReplicaSeenItemsSource} 读 rec-engine 自有的 {@code seen:{user}} 读模型
 *       (由旧Seen及独立LIVE/HISTORY消费者构建)，仅包含已捕获且实际成功的正反馈，不保证全历史完整。</li>
 * </ul>
 */
public interface SeenItemsSource {

    /** 该用户正反馈(CLICK/LIKE/PLAY/RATING)过的物品 id 集合;失败返回空集(fail-open,不过滤)。 */
    Set<Long> seenItems(long userId);

    /** 关闭时不改变已有反馈检查及缓存路径。 */
    default boolean recentClicksEnabled() { return false; }

    /** 直读库和未开启提示的副本沿用原路径。读取失败与没有点击分开处理。 */
    default java.util.Optional<Set<Long>> recentClicks(long userId) {
        return java.util.Optional.of(Set.of());
    }

    /** 只查询有限候选。empty 表示结果未知，不能作为交集为空的证据。 */
    default java.util.Optional<Boolean> intersects(long userId,java.util.List<Long> candidates) {
        return snapshot(userId).map(seen->candidates.stream().anyMatch(seen::contains));
    }

    /** 读取已提交反馈代。没有部署该能力时不得推断版本。 */
    default java.util.Optional<SeenGeneration> generation(long userId) { return java.util.Optional.empty(); }

    /** 只有可区分来源故障与有效空集的实现才能参与版本缓存。 */
    default java.util.Optional<Set<Long>> snapshot(long userId) {
        return java.util.Optional.empty();
    }
}
