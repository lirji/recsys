package com.recsys.recengine.filter;

import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 已交互过滤:取用户**正反馈过**的物品集合,供编排层从召回结果里剔除"已看过"的。
 *
 * <p>口径:只算真实互动 {@code CLICK/LIKE/PLAY/RATING},**排除 IMPRESSION**(曝光是系统每次推荐都写的,
 * 当"已看"过滤会把被推物品永久屏蔽、几次请求后掏空召回池)。只用于**在线编排**(离线 eval 自行按时间切分)。
 *
 * <p><b>P4</b>:读的来源经 {@link SeenItemsSource} 解耦——{@code db}(直读 user_behavior,默认)或
 * {@code replica}(读 {@code seen:{user}} 事件读模型),{@code recsys.behavior.seen-source} 一键切换/回滚。
 * fail-open 在各 source 内实现(异常→空集,不过滤)。
 */
@Component
public class SeenItemsFilter {

    private final SeenItemsSource source;

    public SeenItemsFilter(SeenItemsSource source) {
        this.source = source;
    }

    /** 交付前按本批有限 ID 一次核对。 */
    public java.util.Optional<Boolean> intersects(long userId,java.util.List<Long> candidates) {
        if(candidates.isEmpty()) return java.util.Optional.of(false);
        if(candidates.size()>1000 || candidates.stream().anyMatch(i->i==null || i<1)) return java.util.Optional.empty();
        return source.intersects(userId,candidates);
    }

    /** 关闭时不改变已有反馈检查及缓存路径。 */
    public boolean recentClicksEnabled() { return source.recentClicksEnabled(); }

    /** 只供普通推荐短时去重，不混入正式已看版本和训练数据。 */
    public java.util.Optional<Set<Long>> recentClicks(long userId) {
        return source.recentClicks(userId);
    }

    /** 仅权威或原子副本可以提供本代。 */
    public java.util.Optional<SeenGeneration> generation(long userId) { return source.generation(userId); }

    /** 读失败不可被缓存为空集合。 */
    public java.util.Optional<Set<Long>> snapshot(long userId) {
        return source.snapshot(userId);
    }

    /** 返回该用户正反馈过的物品 id 集合;异常时返回空集(不过滤)。 */
    public Set<Long> seenItems(long userId) {
        return source.seenItems(userId);
    }
}
