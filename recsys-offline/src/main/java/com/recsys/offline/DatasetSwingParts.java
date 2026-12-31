package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import com.recsys.offline.DatasetIndexes.Overlap;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 单次领取内复用用户对交集，按物品分片逐行累加，避免保存整个物品对矩阵。 */
final class DatasetSwingParts {
    static final String STEP = "SWING";
    // 小批次限制按交集中实际保留的物品引用数计量，防止高密度历史将内存放大到用户对规模。
    private static final int MAX_REFERENCES = 4_000_000;
    private final int maxReferences;
    private final DatasetIndexes.CfGraph graph;
    private final List<Long> items;
    private Map<Long, List<Overlap>> byItem;

    DatasetSwingParts(DatasetPreflightJob.Snapshot snapshot, long cutoff) {
        this(snapshot, cutoff, MAX_REFERENCES);
    }

    DatasetSwingParts(DatasetPreflightJob.Snapshot snapshot, long cutoff, int maxReferences) {
        this.maxReferences = maxReferences;
        graph = DatasetCfParts.frozenGraph(snapshot, cutoff);
        items = graph.itemIds();
    }

    List<Step> steps() {
        return List.of(new Step(STEP, Math.ceilDiv(items.size(), DatasetCfParts.SIZE)));
    }

    long rows() { return items.size(); }

    /** 与物品协同过滤按相同顺序划分，无有效交集的物品也保留一行。 */
    List<Long> ids(int part) { return DatasetCfParts.partition(items, part); }

    /** 验证已有检查点无需重建交集。只在首次缺片时构造倒排表，完整构造后才允许复用。 */
    Map<Long, List<Score>> compute(int part) {
        var targets = ids(part);
        checkInterrupted();
        if (byItem == null) {
            var index = new HashMap<Long, List<Overlap>>();
            int[] remaining = {maxReferences};
            DatasetIndexes.forEachOverlap(graph, overlap -> {
                remaining[0] -= overlap.items().size();
                if (remaining[0] < 0) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
                for (Long id : overlap.items()) index.computeIfAbsent(id, k -> new ArrayList<>()).add(overlap);
            });
            byItem = index;
        }
        var rows = new LinkedHashMap<Long, List<Score>>();
        for (long id : targets) {
            checkInterrupted();
            var row = new HashMap<Long, Double>();
            for (var overlap : byItem.getOrDefault(id, List.of())) {
                checkInterrupted();
                for (long next : overlap.items()) {
                    if (next != id) row.merge(next, overlap.weight(), Double::sum);
                }
            }
            rows.put(id, DatasetCfParts.ranked(DatasetIndexes.top(row)));
        }
        return rows;
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }
}
