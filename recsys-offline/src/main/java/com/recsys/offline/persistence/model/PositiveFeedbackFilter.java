package com.recsys.offline.persistence.model;

import java.util.Objects;
import com.recsys.common.constant.FeedbackPolicy;

/** 版本只控制兴趣资格，不改变时间上界或样本重复语义。 */
public record PositiveFeedbackFilter(BehaviorSource source, double minRating, Long maxTs, FeedbackPolicy policy) {
    public PositiveFeedbackFilter {
        Objects.requireNonNull(source);
        Objects.requireNonNull(policy);
    }

    /** 兼容历史任务。 */
    public PositiveFeedbackFilter(BehaviorSource source, double minRating, Long maxTs) {
        this(source, minRating, maxTs, FeedbackPolicy.LEGACY);
    }

    public boolean isV2() { return policy == FeedbackPolicy.V2; }
}
