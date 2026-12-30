package com.recsys.recall.channel;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import java.util.*;
import java.util.function.BiConsumer;

/** ItemCF 与 Swing 共用逐种子配额和最高分归并。读取方按倒排顺序提供邻居，不承担候选合并。 */
public final class NeighborRecall {
    private NeighborRecall() {}

    @FunctionalInterface
    public interface Index {
        /** 按相似度从高到低提供至多 limit 个邻居。 */
        void visit(long seed, int limit, BiConsumer<Long,Double> accept);
    }

    /** 保留首次出现顺序供在线多路合并使用。诊断展示的确定性排序在归并后执行。 */
    public static List<RecallItem> collect(RecallChannel channel, List<Long> seeds, int quota, Index index) {
        if (seeds.isEmpty()) return List.of();
        int limit = Math.max(5,quota / seeds.size());
        var best = new LinkedHashMap<Long,Double>();
        BiConsumer<Long,Double> accept = (id, score) -> best.merge(id,score,Math::max);
        for (long seed : seeds) index.visit(seed,limit,accept);
        var result = new ArrayList<RecallItem>(best.size());
        best.forEach((id,score) -> result.add(new RecallItem(id,score,channel)));
        return result;
    }
}
