package com.recsys.common.constant;

/** 反馈口径只控制兴趣信号。已交互、曝光分母和有归因的训练标签由各自事实决定。 */
public enum FeedbackPolicy {
    LEGACY("legacy"), V2("v2");

    private final String code;

    FeedbackPolicy(String code) { this.code = code; }

    /** 对外版本不使用枚举名，未知配置不能静默回到旧口径。 */
    public static FeedbackPolicy parse(String code) {
        for (var policy : values()) if (policy.code.equals(code)) return policy;
        throw new IllegalArgumentException(com.recsys.common.error.ErrorCode.VALIDATION_FAILED.displayMessage());
    }

    /** 曝光不代表交互。低评分仍是已看，不能据此继续推荐同一内容。 */
    public static boolean interacted(ActionType action) {
        return action != null && action != ActionType.IMPRESSION;
    }

    /** v2 暂不推定播放单位与有效时长。显式评分按原尺度保留，只有高分进入热度。 */
    public static double interestWeight(ActionType action, Double value) {
        return switch (action) {
            case CLICK -> 1;
            case LIKE -> 2;
            case RATING -> value != null && value >= 4 && value <= 5 ? value : 0;
            case PLAY, IMPRESSION -> 0;
        };
    }
}
