package com.recsys.recengine.personal;

import com.recsys.common.personal.Preferences.Snapshot;
import com.recsys.content.Item;
import com.recsys.recengine.rerank.RerankCandidate;

import java.util.*;
import java.util.function.Function;

/** 本人硬限制先于普通已看过滤。全看完时的恢复只能取自这一集合。 */
public record PersonalRanking(Snapshot preferences, Function<List<Long>,Set<Long>> permitted,
                              SessionInterestScorer interests,ObjectivePilot.Target objectives) {
    /** 未选择多目标的请求始终保留原融合。 */
    public PersonalRanking(Snapshot preferences,Function<List<Long>,Set<Long>> permitted,SessionInterestScorer interests) {
        this(preferences,permitted,interests,null);
    }
    /** 不带会话的请求保留原策略。 */
    public PersonalRanking(Snapshot preferences,Function<List<Long>,Set<Long>> permitted) {
        this(preferences,permitted,SessionInterestScorer.NONE);
    }
    public PersonalRanking {
        Objects.requireNonNull(preferences);
        Objects.requireNonNull(permitted);
        Objects.requireNonNull(interests);
    }

    /** 交集去重后批查内容范围，空范围明确返回空；依赖未知抛错。 */
    public Set<Long> eligible(List<Long> ids) {
        var candidates=ids.stream().filter(x->x!=null&&x>0&&!preferences.blocked(x)).distinct().toList();
        if(candidates.isEmpty()) return Set.of();
        var allowed=new HashSet<>(Objects.requireNonNull(permitted.apply(candidates)));
        allowed.retainAll(candidates);
        return Set.copyOf(allowed);
    }

    /** 精排后、重排前按授权规则降权。负分也只能降低，按物品号稳定打破并列。 */
    public List<RerankCandidate> apply(List<RerankCandidate> candidates,Map<Long,Item> items) {
        List<RerankCandidate> result=new ArrayList<>(candidates.size());
        for (var candidate:candidates) {
            var item=items.get(candidate.itemId());
            if(item==null || item.itemId()!=candidate.itemId()) continue;
            int weight=preferences.weight(item.itemId(),item.category());
            if(weight==0) continue;
            double score=interests.apply(candidate.score(),item.category());
            score-=Math.abs(score)*(1000-weight)/1000.0;
            if(!Double.isFinite(score)) throw new IllegalStateException("候选打分不可用");
            result.add(new RerankCandidate(candidate.itemId(),score));
        }
        result.sort(Comparator.comparingDouble(RerankCandidate::score).reversed().thenComparingLong(RerankCandidate::itemId));
        return result;
    }
}
