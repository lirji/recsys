package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/** 沿用冻结特征的全历史口径。按原文件行序累加每个物品的全部贡献，排序后才切片。 */
final class DatasetHotParts {
    private static final int SIZE = 128;
    private final List<Score> ranking;

    DatasetHotParts(DatasetPreflightJob.Snapshot snapshot, long cutoff) {
        if (cutoff <= 0) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        var scores = new HashMap<Long, Double>();
        for (var rating : snapshot.ratings()) {
            if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
            if (rating.eventSeconds() > cutoff) continue;
            double weight = FeedbackPolicy.interestWeight(ActionType.RATING, rating.halfStars() / 2.0);
            if (weight > 0) scores.merge(rating.itemId(), weight, Double::sum);
        }
        if (scores.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
        ranking = scores.entrySet().stream().map(e -> new Score(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingDouble(Score::score).reversed().thenComparingLong(Score::id)).toList();
    }

    int count() { return Math.ceilDiv(ranking.size(), SIZE); }
    int rows() { return ranking.size(); }

    /** 分片边界按最终名次，保留所有同分物品。 */
    List<Score> page(int part) {
        if (part < 0 || part >= count()) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        int start = part * SIZE;
        return ranking.subList(start, Math.min(start + SIZE, ranking.size()));
    }
}
