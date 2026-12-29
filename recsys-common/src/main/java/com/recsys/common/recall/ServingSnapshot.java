package com.recsys.common.recall;

import java.util.Map;

/** 单实例滑动窗口内的真实执行聚合。只有请求和物品计数，不含主体或查询文本。 */
public record ServingSnapshot(int schemaVersion, String scope, String instance, String featureRelease, String rankSha,
                              long from, long observedAt, long members, long ready, long requested, long adopted,
                              long fallback, Map<String,Lane> lanes) {
    /** 路的执行次数、按预算返回次数、去重候选及独有候选贡献。 */
    public record Lane(long requested, long onTime, long returned, long unique) {}
}
