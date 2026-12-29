package com.recsys.common.recall;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 召回 explain 收集器(可变 sink)。仅当调用方需要 explain 时挂到 {@link RecallContext#explain()},
 * 让 {@code MultiChannelRecallService} 把**去重前每路原始召回数**填进来 —— 这是内部本已算出、
 * 平时随 perChannel 丢弃的真值。为 null 时召回热路径零改动、零额外分配。
 *
 * <p>非线程安全:约定由单个召回请求在合并阶段(单线程)写入,各路并行调用只读 ctx 不写 sink。
 */
public final class RecallExplain {

    private final Map<RecallChannel, Integer> perChannel = new LinkedHashMap<>();

    private final java.util.EnumSet<RecallChannel> onTime = java.util.EnumSet.noneOf(RecallChannel.class);

    /** 只有完整返回的路记为准时，空结果与超时分别统计。 */
    public void complete(RecallChannel channel, int count, boolean completed) {
        record(channel, count);
        if (completed) onTime.add(channel);
    }

    /** 请求线程在合并后读取，避免异步迟到结果改写窗口。 */
    public boolean onTime(RecallChannel channel) { return onTime.contains(channel); }

    /** 记某召回路去重前的原始召回条数(同路多次累加)。 */
    public void record(RecallChannel channel, int rawCount) {
        perChannel.merge(channel, rawCount, Integer::sum);
    }

    /** 去重前每路原始召回数(channel → rawCount)。 */
    public Map<RecallChannel, Integer> perChannel() {
        return perChannel;
    }
}
