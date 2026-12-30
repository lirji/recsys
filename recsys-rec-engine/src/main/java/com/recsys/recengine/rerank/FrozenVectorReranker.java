package com.recsys.recengine.rerank;

import com.recsys.common.dto.RecommendItem;
import java.util.*;
import java.util.function.ToDoubleBiFunction;

/** 诊断专用，不注册为线上策略。完整校验冻结矩阵后再计算，禁止缺行时退回类目。 */
public record FrozenVectorReranker(String name, Map<Long,List<Float>> vectors) implements Reranker {
    @Override
    public List<RecommendItem> rerank(List<RerankCandidate> fused, RerankInput in) {
        var rows = new HashMap<Long,float[]>();
        for (var candidate : fused) {
            var row = vectors.get(candidate.itemId());
            if (row == null || row.size() != 6) throw new IllegalArgumentException("重排向量缺失或维度错误");
            float[] values = new float[row.size()];
            float norm = 0;
            for (int i=0;i<values.length;i++) {
                values[i] = row.get(i);
                norm += values[i]*values[i];
            }
            if (!Float.isFinite(norm) || norm == 0 || rows.put(candidate.itemId(),values) != null)
                throw new IllegalArgumentException("重排向量非法或候选重复");
        }
        ToDoubleBiFunction<Long,Long> similarity = (a,b) -> Math.max(0,MmrReranker.cosine(rows.get(a),rows.get(b)));
        var order = switch (name) {
            case "mmr" -> MmrReranker.select(fused,in.size(),in.doubleParam("lambda",0.7),similarity);
            case "dpp" -> DppReranker.select(fused,in.size(),in.doubleParam("dppAlpha",1.0),similarity);
            default -> throw new IllegalArgumentException("未知向量重排策略");
        };
        return order.stream().map(c -> build(c,in)).toList();
    }
}
