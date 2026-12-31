package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 按最终目标分片，计算一行时从冻结邻接表读取跨片贡献，不物化全量共现矩阵。 */
final class DatasetCfParts {
    static final String ITEM = "ITEM_CF";
    static final String USER = "USER_CF";
    static final int SIZE = 128;
    private static final Comparator<Score> ORDER = Comparator.comparingDouble(Score::score)
            .reversed().thenComparingLong(Score::id);
    private final DatasetIndexes.CfGraph graph;
    private final List<Long> itemIds;
    private final List<Long> userIds;

    /** 两种输出的候选均为物品编号。 */
    record Score(long id, double score) {}

    /** 与冻结特征索引共用正反馈策略、时间边界和历史裁剪顺序。 */
    DatasetCfParts(DatasetPreflightJob.Snapshot snapshot, long cutoff) {
        graph = frozenGraph(snapshot, cutoff);
        itemIds = graph.itemIds();
        userIds = graph.userIds();
    }

    /** 协同过滤和 Swing 必须基于同一份截止时间与正反馈判定。 */
    static DatasetIndexes.CfGraph frozenGraph(DatasetPreflightJob.Snapshot snapshot, long cutoff) {
        if (cutoff <= 0) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        var movies = new HashSet<Long>();
        for (var movie : snapshot.movies()) {
            if (!movies.add(movie.itemId())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        var positive = new TreeMap<Long, List<Sample>>();
        for (var rating : snapshot.ratings()) {
            checkInterrupted();
            double stars = rating.halfStars() / 2.0;
            if (rating.eventSeconds() > cutoff || FeedbackPolicy.interestWeight(ActionType.RATING, stars) <= 0) continue;
            if (!movies.contains(rating.itemId())) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
            positive.computeIfAbsent(rating.userId(), ignored -> new ArrayList<>())
                    .add(new Sample(rating.rowNo(), rating.userId(), rating.itemId(), stars, "", rating.eventSeconds()));
        }
        if (positive.isEmpty()) throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
        return new DatasetIndexes.CfGraph(positive);
    }

    List<Step> steps() {
        return List.of(new Step(ITEM, Math.ceilDiv(itemIds.size(), SIZE)),
                new Step(USER, Math.ceilDiv(userIds.size(), SIZE)));
    }

    long rows() { return (long) itemIds.size() + userIds.size(); }

    /** 按编号升序切分，空结果行也有明确归属，便于恢复时核验覆盖范围。 */
    List<Long> ids(String step, int part) {
        List<Long> all;
        if (ITEM.equals(step)) all = itemIds;
        else if (USER.equals(step)) all = userIds;
        else throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        return partition(all, part);
    }

    static List<Long> partition(List<Long> all, int part) {
        if (part < 0 || part >= Math.ceilDiv(all.size(), SIZE)) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        int start = part * SIZE;
        return all.subList(start, Math.min(start + SIZE, all.size()));
    }

    /** 只保留当前片最终排序的候选，单独重算任意片与全量构建一致。 */
    Map<Long, List<Score>> compute(String step, int part) {
        var rows = new LinkedHashMap<Long, List<Score>>();
        for (long id : ids(step, part)) {
            checkInterrupted();
            var scores = ITEM.equals(step) ? graph.itemRow(id) : graph.userRow(id);
            rows.put(id, ranked(scores));
        }
        return rows;
    }

    static List<Score> ranked(Map<Long, Double> scores) {
        return scores.entrySet().stream().map(e -> new Score(e.getKey(), e.getValue())).sorted(ORDER).toList();
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }
}
