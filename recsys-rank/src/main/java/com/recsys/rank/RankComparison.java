package com.recsys.rank;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.feature.FeatureService;
import com.recsys.common.rank.RankedItem;
import com.recsys.content.ContentService;

import java.util.*;

/** 仅对给定候选比较规则与五维 ONNX。无分桶、影子、归因、曝光、收费或结果缓存依赖。 */
public final class RankComparison {
    private RankComparison() {}

    public record Row(long itemId, double ruleScore, int rulePosition, Double modelScore,
                      Integer modelPosition, Integer gained) {}
    public record Result(UUID batch, String requested, String served, String artifact, String reason,
                         boolean comparable, long ruleMicros, long modelMicros, List<Row> rows) {}

    /** 同一组有序候选只读取一次。特征缺失不把默认值当成有效的模型对照。 */
    public static Result compare(long user, List<Long> candidates, FeatureService features,
                                 ContentService content, RuleRankService rule, OnnxRankService model) {
        if (user <= 0 || candidates == null || candidates.size() < 2 || candidates.size() > 100
                || candidates.stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(candidates).size() != candidates.size()) {
            throw new PublicErrorException(ErrorCode.VALIDATION_FAILED);
        }
        var ids = List.copyOf(candidates);
        var items = content.findByIds(ids);
        var profile = features.userFeatures(user);
        var values = features.itemFeatures(ids);
        if (!valid(profile, "user_act_norm", "user_avg_rating")
                || ids.stream().anyMatch(id -> items.get(id) == null
                || !valid(values.get(id), "item_pop_norm", "item_avg_rating"))) {
            return new Result(UUID.randomUUID(), "onnx", "none", null, "missing_inputs", false, 0, 0, List.of());
        }
        long start = System.nanoTime();
        var ranked = rule.score(ids, profile, values, items);
        long elapsed = (System.nanoTime() - start) / 1000;
        var frozen = new HashMap<Long, Map<String, Double>>();
        for (var row : ranked) frozen.put(row.itemId(), row.featureSnapshot());
        float[][] input = new float[ids.size()][FeatureAssembler.dim()];
        for (int i = 0; i < ids.size(); i++) {
            for (int j = 0; j < input[i].length; j++) {
                input[i][j] = frozen.get(ids.get(i)).get(FeatureAssembler.FEATURE_ORDER.get(j)).floatValue();
                if (!Float.isFinite(input[i][j])) throw new PublicErrorException(ErrorCode.VALIDATION_FAILED);
            }
        }
        var scores = new LinkedHashMap<Long, Double>();
        String reason = "model_unavailable";
        long modelStart = System.nanoTime();
        if (model != null && model.isReady() && model.artifact() != null) {
            try {
                var predictions = model.predictSnapshot(input);
                for (int i = 0; i < ids.size(); i++) scores.put(ids.get(i), (double) predictions[i]);
                reason = "ok";
            } catch (Exception failure) {
                scores.clear();
                reason = "inference_failed";
            }
        }
        long inference = (System.nanoTime() - modelStart) / 1000;
        // 分数一样时，两侧都保持原始候选次序。
        var positions = new HashMap<Long, Integer>();
        scores.entrySet().stream().sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .forEachOrdered(e -> positions.put(e.getKey(), positions.size() + 1));
        var rows = new ArrayList<Row>();
        for (RankedItem item : ranked) {
            int position = rows.size() + 1;
            Integer other = positions.get(item.itemId());
            rows.add(new Row(item.itemId(), item.score(), position, scores.get(item.itemId()), other,
                    other == null ? null : position - other));
        }
        boolean ok = !scores.isEmpty();
        return new Result(UUID.randomUUID(), "onnx", ok ? "onnx" : "none", ok ? model.artifact() : null,
                reason, ok, elapsed, inference, List.copyOf(rows));
    }

    private static boolean valid(Map<String, Double> fields, String activity, String rating) {
        return fields != null && fields.getOrDefault(activity, 0d) > 0 && fields.get(activity) <= 1
                && fields.getOrDefault(rating, 0d) > 0 && fields.get(rating) <= 5;
    }
}
