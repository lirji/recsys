package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.query.QueryTokens;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 小批次可重算索引。逐行归一和裁剪，避免把整个物品共现矩阵留在内存。 */
record DatasetIndexes(Map<Long, Map<Long, Double>> itemCf, Map<Long, Map<Long, Double>> userCf,
                      Map<Long, Map<Long, Double>> swing, IdfJob.IdfSnapshot idf) {
    // 与 ItemCfJob、UserCfJob、SwingJob 的缺省参数保持一致，参数变化时升级清单版本。
    private static final int TOP = 50;
    private static final int MAX_HISTORY = 500;
    private static final int MAX_POPULARITY = 1000;
    private static final int MAX_OVERLAP = 200;

    /** 全量与分片共用同一邻接关系，避免截断范围、浮点累加顺序或同分规则漂移。 */
    static final class CfGraph {
        private final Map<Long, Set<Long>> users = new TreeMap<>();
        private final Map<Long, Set<Long>> items = new TreeMap<>();

        CfGraph(Map<Long, List<Sample>> positive) {
            var recent = Comparator.comparingLong(Sample::eventSeconds).thenComparingInt(Sample::rowNo).reversed();
            positive.forEach((user, rows) -> {
                checkInterrupted();
                Set<Long> ids = rows.stream().sorted(recent).map(Sample::itemId).distinct().limit(MAX_HISTORY)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                users.put(user, ids);
                for (long id : ids) items.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(user);
            });
        }

        List<Long> itemIds() { return List.copyOf(items.keySet()); }
        List<Long> userIds() { return List.copyOf(users.keySet()); }

        Map<Long, Double> itemRow(long seed) {
            return cosine(seed, items, users, MAX_HISTORY);
        }

        /** 相似用户按编号累加，只对未看物品排序。用户编号与物品编号可以相同。 */
        Map<Long, Double> userRow(long user) {
            var seen = users.get(user);
            Map<Long, Double> scores = new HashMap<>();
            cosine(user, users, items, MAX_POPULARITY).forEach((other, similarity) -> {
                for (long item : users.get(other)) {
                    if (!seen.contains(item)) scores.merge(item, similarity, Double::sum);
                }
            });
            return top(scores);
        }
    }

    static DatasetIndexes build(Map<Long, List<Sample>> positive, DatasetMapper mapper, String dataset) {
        var graph = new CfGraph(positive);
        var i2i = new TreeMap<Long, Map<Long, Double>>();
        var u2u = new TreeMap<Long, Map<Long, Double>>();
        graph.items.keySet().forEach(seed -> put(i2i, seed, graph.itemRow(seed)));
        graph.users.keySet().forEach(user -> put(u2u, user, graph.userRow(user)));
        var swing = swing(graph);
        var idf = idf(mapper, dataset);
        if (i2i.isEmpty() || u2u.isEmpty() || swing.isEmpty() || idf.totalDocuments() == 0
                || idf.lexemes().isEmpty() || idf.rawTerms().isEmpty()) {
            throw new PublicErrorException(ErrorCode.JOB_NO_RECALL_OUTPUT);
        }
        return new DatasetIndexes(i2i, u2u, swing, idf);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }

    /** 逐行归并全部用户组或物品组贡献。分母从完整邻接表取支持度，只在归并结束后截断。 */
    private static Map<Long, Double> cosine(long seed, Map<Long, Set<Long>> forward,
                                            Map<Long, Set<Long>> inverse, int limit) {
        var row = new HashMap<Long, Double>();
        var edges = forward.get(seed);
        for (long key : edges) {
            checkInterrupted();
            var group = inverse.get(key);
            if (group.size() > limit) continue;
            double weight = 1.0 / Math.log(1.0 + group.size());
            for (long other : group) if (other != seed) row.merge(other, weight, Double::sum);
        }
        row.replaceAll((id, value) -> value / Math.sqrt((double) edges.size() * forward.get(id).size()));
        return top(row);
    }

    /** 每对用户只产生一份完整交集，共享权重基于整个交集计算，不能按输出片裁剪。 */
    record Overlap(List<Long> items, double weight) { }

    /** 两层都按用户号升序遍历，确保串行与分片的浮点加法顺序完全相同。 */
    static void forEachOverlap(CfGraph graph, Consumer<Overlap> consumer) {
        graph.users.forEach((user, history) -> {
            checkInterrupted();
            var neighbors = new TreeSet<Long>();
            for (long id : history) {
                for (long other : graph.items.get(id)) if (other > user) neighbors.add(other);
            }
            for (long other : neighbors) {
                checkInterrupted();
                var common = new ArrayList<Long>();
                var seen = graph.users.get(other);
                for (Long id : history) if (seen.contains(id)) common.add(id);
                if (common.size() < 2 || common.size() > MAX_OVERLAP) continue;
                consumer.accept(new Overlap(List.copyOf(common), 1.0 / (1.0 + common.size())));
            }
        });
    }

    private static Map<Long, Map<Long, Double>> swing(CfGraph graph) {
        Map<Long, Map<Long, Double>> counts = new HashMap<>();
        forEachOverlap(graph, overlap -> {
            for (long id : overlap.items()) {
                var row = counts.computeIfAbsent(id, k -> new HashMap<>());
                for (long next : overlap.items()) if (next != id) row.merge(next, overlap.weight(), Double::sum);
            }
        });
        var out = new TreeMap<Long, Map<Long, Double>>();
        counts.forEach((key, row) -> put(out, key, top(row)));
        return out;
    }

    private static void put(Map<Long, Map<Long, Double>> out, long id, Map<Long, Double> scores) {
        if (!scores.isEmpty()) out.put(id, scores);
    }

    /** 同分优先较小编号；写入、重算和摘要不依赖 HashMap 迭代次序。 */
    static Map<Long, Double> top(Map<Long, Double> row) {
        var order = Map.Entry.<Long, Double>comparingByValue()
                .thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder()));
        var heap = new PriorityQueue<>(TOP, order);
        for (var e : row.entrySet()) {
            if (heap.size() == TOP && order.compare(e, heap.peek()) <= 0) continue;
            heap.offer(e);
            if (heap.size() > TOP) heap.poll();
        }
        var result = new TreeMap<Long, Double>();
        for (var e : heap) result.put(e.getKey(), e.getValue());
        return result;
    }

    private static IdfJob.IdfSnapshot idf(DatasetMapper mapper, String dataset) {
        var docs = mapper.corpus(dataset);
        var all = new HashSet<String>();
        docs.forEach(text -> all.addAll(QueryTokens.tokenize(text)));
        var tokens = List.copyOf(all);
        var aliases = new HashMap<String, String>();
        for (int i = 0; i < tokens.size(); i += 2000) {
            mapper.lexemes(tokens.subList(i, Math.min(tokens.size(), i + 2000)))
                    .forEach(t -> aliases.put(t.raw(), t.lexeme()));
        }
        var df = new HashMap<String, Long>();
        mapper.frequencies(dataset).forEach(e -> df.put(e.word(), e.documents()));
        return IdfJob.snapshot(docs.size(), 1, df, aliases);
    }
}
