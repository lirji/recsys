package com.recsys.rank;

import java.util.List;

/** 五个条件输出对应四个曝光期望目标。权重和惩罚随校准版本一起冻结。 */
public record MultiObjectivePolicy(List<Double> weights,double repeatPenalty,double fatiguePenalty,int categoryLimit) {
    public static final List<String> HEADS=List.of("click","play","watched","completed","favorite");
    public static final String CALIBRATION="conditional-logit-v1";

    public static final String CALIBRATION_V2="conditional-logit-v2";
    static final String POLICY_SHA="0dbed364a47b5c74a39108f92b7fa22aa8a4fe400f15702db2b55de441a28377";

    public MultiObjectivePolicy {
        weights=List.copyOf(weights);
        if(weights.size()!=4 || weights.stream().anyMatch(value->!unit(value))
                || Math.abs(weights.stream().mapToDouble(Double::doubleValue).sum()-1)>1e-9
                || !unit(repeatPenalty) || !unit(fatiguePenalty) || categoryLimit<1 || categoryLimit>50) {
            throw new IllegalArgumentException("多目标权重或约束无效");
        }
    }

    /** 时长和完播以已播放为条件，收藏以点击为条件，任何一个输出缺失都不允许重新归一。 */
    public record Heads(double click,double play,double watched,double completed,double favorite) {
        public Heads {
            if(!unit(click) || !unit(play) || !unit(watched) || !unit(completed) || !unit(favorite)) {
                throw new IllegalArgumentException("多目标输出异常");
            }
        }
    }

    /** 记录每一项加权期望值和两项扣减，供实际交付复核。 */
    public record Score(double click,double watched,double completed,double favorite,double repeat,double fatigue) {
        public Score {
            if(!unit(click) || !unit(watched) || !unit(completed) || !unit(favorite)
                    || !unit(repeat) || !unit(fatigue)) throw new IllegalArgumentException("目标贡献无效");
        }

        /** 仅替代已准入候选的基础融合分，偏好、会话和多样性限制仍然后置执行。 */
        public double total() { return click+watched+completed+favorite-repeat-fatigue; }
    }

    /** 按一次可见曝光计期望收益，不直接加总不同条件下的概率。 */
    public Score score(Heads h,boolean repeated,double fatigue) {
        if(!unit(fatigue)) throw new IllegalArgumentException("疲劳度无效");
        double play=h.click*h.play;
        return new Score(weights.get(0)*h.click,weights.get(1)*play*h.watched,weights.get(2)*play*h.completed,
                weights.get(3)*h.click*h.favorite,repeated?repeatPenalty:0,fatiguePenalty*fatigue);
    }

    private static boolean unit(double value) { return Double.isFinite(value) && value>=0 && value<=1; }
}
