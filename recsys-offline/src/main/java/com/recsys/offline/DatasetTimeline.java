package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import com.recsys.rank.FeatureAssembler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/** 单次领取独占的时间线。特征只使用严格早于当前秒的评分，恢复时按相同顺序重放已提交前缀。 */
final class DatasetTimeline {
    static final int SIZE = 2048;
    static final int NEGATIVES = 2;
    static final int MAX_HISTORY = 20;
    static final int SEED = 42;
    private static final double SCALE = Math.log1p(Integer.MAX_VALUE);

    record Candidate(long item, String category, List<Double> dense) {}
    record Event(int row, long seconds, long user, boolean liked, Candidate target,
                 List<Candidate> singleNegatives, List<Candidate> multiNegatives,
                 List<Long> history, List<String> categories) {}

    private final List<String> order;
    private final Map<Long, String> categories = new TreeMap<>();
    private final List<Long> items;
    private final List<Rating> ratings;
    private final long split;
    private final Random single = new Random(SEED);
    private final Random multi = new Random(SEED);
    private final AsOfFeatureBuilder features = new AsOfFeatureBuilder(SCALE, SCALE);
    private final Map<Long, Set<Long>> excluded = new HashMap<>();
    private final Map<Long, ArrayDeque<Long>> history = new HashMap<>();
    private int groupStart;
    private int groupEnd;
    private int nextPart;

    /** 训练样本和冻结截点对照须使用相同的主类目。 */
    static String primaryCategory(String raw) {
        var genres = raw.trim();
        return genres.isEmpty() || genres.equals("(no genres listed)")
                ? "Unknown" : genres.split("\\|", 2)[0].trim();
    }

    /** 目录采用冻结库首类目规则。时间切分按全局事件数定位，同一秒整体归入同一侧。 */
    DatasetTimeline(DatasetPreflightJob.Snapshot snapshot, long cutoff, int dimensions) {
        if (cutoff <= 0 || (dimensions != 5 && dimensions != 8)) throw invalid();
        order = dimensions == 5 ? FeatureAssembler.FEATURE_ORDER : FeatureAssembler.EXTENDED_ORDER;
        for (var movie : snapshot.movies()) {
            checkInterrupted();
            String category = primaryCategory(movie.genres());
            check(movie.itemId() > 0 && !category.isBlank()
                    && category.chars().noneMatch(c -> ",|\"\r\n".indexOf(c) >= 0)
                    && categories.putIfAbsent(movie.itemId(), category) == null);
        }
        items = List.copyOf(categories.keySet());
        var ordered = new ArrayList<Rating>();
        for (var rating : snapshot.ratings()) {
            checkInterrupted();
            if (rating.eventSeconds() > cutoff) continue;
            check(rating.rowNo() > 0 && rating.userId() > 0 && rating.eventSeconds() > 0
                    && rating.halfStars() >= 1 && rating.halfStars() <= 10 && categories.containsKey(rating.itemId()));
            ordered.add(rating);
        }
        ordered.sort(Comparator.comparingLong(Rating::eventSeconds).thenComparingInt(Rating::rowNo));
        ratings = List.copyOf(ordered);
        if (ratings.size() < 2 || ratings.getFirst().eventSeconds() == ratings.getLast().eventSeconds()) {
            throw new PublicErrorException(ErrorCode.JOB_NO_BEHAVIOR);
        }
        int boundary = (int) (ratings.size() * 4L / 5);
        while (ratings.get(boundary).eventSeconds() == ratings.getFirst().eventSeconds()) boundary++;
        split = ratings.get(boundary).eventSeconds();
    }

    int count() { return Math.ceilDiv(ratings.size(), SIZE); }
    long split() { return split; }
    long rows() { return ratings.size(); }

    int size(int part) {
        if (part < 0 || part >= count()) throw invalid();
        return Math.min(SIZE, ratings.size() - part * SIZE);
    }

    /** 两种样本共享目标特征和历史，低星仅为多任务交互目标。 */
    List<Event> next(int part) { return advance(part, true); }

    /** 接管时只补齐聚合、序列和独立随机流，不重新装配已提交的候选向量。 */
    void skip(int part) { advance(part, false); }

    private List<Event> advance(int part, boolean emit) {
        if (part != nextPart) throw invalid();
        int size = size(part);
        var rows = new ArrayList<Event>(emit ? size : 0);
        // 中断或异常使本次尝试失效，不能在部分更新的状态上重试。
        nextPart = -1;
        for (int i = part * SIZE; i < part * SIZE + size; i++) {
            checkInterrupted();
            var rating = ratings.get(i);
            if (i == groupEnd) beginGroup(i);
            boolean liked = liked(rating);
            int singleStart = liked ? single.nextInt(items.size()) : -1;
            int multiStart = multi.nextInt(items.size());
            if (emit) {
                long user = rating.userId();
                var values = features.snapshotUser(user);
                List<Long> prior = history.containsKey(user) ? List.copyOf(history.get(user)) : List.of();
                rows.add(new Event(rating.rowNo(), rating.eventSeconds(), user, liked, candidate(values, rating.itemId()),
                        liked ? negatives(user, values, singleStart) : List.of(), negatives(user, values, multiStart),
                        prior, prior.stream().map(categories::get).toList()));
            }
            if (i + 1 == groupEnd) applyGroup();
        }
        nextPart = part + 1;
        return List.copyOf(rows);
    }

    /** 相比旧导出器，负例再排除同用户同秒的全部交互，哪怕它们分属不同片。 */
    private void beginGroup(int start) {
        groupStart = start;
        long time = ratings.get(start).eventSeconds();
        while (groupEnd < ratings.size() && ratings.get(groupEnd).eventSeconds() == time) {
            checkInterrupted();
            var rating = ratings.get(groupEnd++);
            check(excluded.computeIfAbsent(rating.userId(), key -> new HashSet<>()).add(rating.itemId()));
        }
    }

    /** 只有整秒的所有快照都生成后，才按行号更新评分统计与最近正反馈。 */
    private void applyGroup() {
        for (int i = groupStart; i < groupEnd; i++) {
            checkInterrupted();
            var rating = ratings.get(i);
            features.apply(rating.userId(), rating.itemId(), rating.halfStars() / 2.0, categories.get(rating.itemId()));
            if (liked(rating)) {
                var queue = history.computeIfAbsent(rating.userId(), ignored -> new ArrayDeque<>());
                queue.addLast(rating.itemId());
                if (queue.size() > MAX_HISTORY) queue.removeFirst();
            }
        }
    }

    private static boolean liked(Rating rating) {
        return FeedbackPolicy.interestWeight(ActionType.RATING, rating.halfStars() / 2.0) > 0;
    }

    /** 随机起点后至多扫描一圈。目录耗尽保留缺额，不重复选取。 */
    private List<Candidate> negatives(long user, Map<String, Double> values, int start) {
        var blocked = excluded.get(user);
        int limit = Math.min(NEGATIVES, items.size() - blocked.size());
        var result = new ArrayList<Candidate>(limit);
        for (int i = 0; i < items.size() && result.size() < limit; i++) {
            long item = items.get((start + i) % items.size());
            if (!blocked.contains(item)) result.add(candidate(values, item));
        }
        return List.copyOf(result);
    }

    private Candidate candidate(Map<String, Double> values, long item) {
        String category = categories.get(item);
        var featuresForItem = FeatureAssembler.assemble(values, features.snapshotItem(item), category, order);
        var dense = new ArrayList<Double>(order.size());
        for (double value : featuresForItem) {
            check(Double.isFinite(value));
            dense.add(value);
        }
        return new Candidate(item, category, List.copyOf(dense));
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }

    private static PublicErrorException invalid() { return new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT); }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
    }
}
