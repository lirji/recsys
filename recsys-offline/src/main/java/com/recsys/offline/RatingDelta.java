package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.offline.DatasetFeaturesJob.Data;
import com.recsys.offline.DatasetFeaturesJob.Stats;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;

import java.util.*;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 同一冻结评分批次上的修订差量。先找出贡献变化和归一化闭包，再按原始评分重算受影响的实体。 */
final class RatingDelta {
    private final Map<Long,Integer> oldItems = new TreeMap<>(), oldUsers = new TreeMap<>();
    private final Map<Long,Integer> items = new TreeMap<>(), users = new TreeMap<>();
    private final Set<Long> changedItems = new HashSet<>(), changedUsers = new HashSet<>();
    private final Map<Long,Double> oldHot = new TreeMap<>(), hotChanges = new TreeMap<>();
    private int oldRows, rows;

    /** 删除按双方展开。评分只可能是半星，热度差量的加减没有十进制舍入误差。 */
    private void observe(Sample before, Sample after) {
        if (before != null) {
            oldRows++;
            oldItems.merge(before.itemId(), 1, Integer::sum);
            oldUsers.merge(before.userId(), 1, Integer::sum);
            if (weight(before) > 0) oldHot.merge(before.itemId(), weight(before), Double::sum);
        }
        if (after != null) {
            rows++;
            items.merge(after.itemId(), 1, Integer::sum);
            users.merge(after.userId(), 1, Integer::sum);
        }
        if (Objects.equals(before, after)) return;
        // 同一批次只追加删除和订正，不允许复活已撤销评分。
        require(before != null);
        changedItems.add(before.itemId());
        changedUsers.add(before.userId());
        hotChanges.merge(before.itemId(), weight(after) - weight(before), Double::sum);
    }

    private static double weight(Sample row) {
        return row == null ? 0 : FeedbackPolicy.interestWeight(ActionType.RATING, row.rating());
    }

    /** 第一遍只计数并识别受影响集合。计数最大值改变会使该侧所有归一化值失效。 */
    static RatingDelta inspect(DatasetCheckSource source, FeatureRevisions previous,
                               FeatureRevisions current, int expected) throws InterruptedException {
        var delta = new RatingDelta();
        source.verifiedRatings(rating -> {
            // 这里只判断两版贡献是否相同，类别与原行一起冻结，聚合阶段再由训练库返回。
            var row = new Sample(rating.rowNo(), rating.userId(), rating.itemId(),
                    rating.halfStars() / 2.0, "", rating.eventSeconds());
            delta.observe(previous.apply(row), current.apply(row));
        });
        previous.verify(expected);
        current.verify(expected);
        if (delta.hot().isEmpty()) throw new com.recsys.common.error.PublicErrorException(
                com.recsys.common.error.ErrorCode.JOB_NO_BEHAVIOR);
        if (!Collections.max(delta.oldItems.values()).equals(Collections.max(delta.items.values())))
            delta.changedItems.addAll(delta.items.keySet());
        if (!Collections.max(delta.oldUsers.values()).equals(Collections.max(delta.users.values())))
            delta.changedUsers.addAll(delta.users.keySet());
        return delta;
    }

    private Map<Long,Double> hot() {
        var result = new TreeMap<>(oldHot);
        hotChanges.forEach((id, change) -> {
            double score = result.getOrDefault(id, 0d) + change;
            require(score >= 0);
            if (score == 0) result.remove(id);
            else result.put(id, score);
        });
        return result;
    }

    /** 基代由实际 Redis 字段、冻结行计数及旧热榜重建，须先核对签名和每个分区才能复用。 */
    Data load(FeaturePublisher publisher, FeatureRelease base) {
        return new Data(oldRows, publisher.frozen(base, oldItems, true), publisher.frozen(base, oldUsers, false), oldHot);
    }

    /** 第二遍只聚合需要重写的实体。沿用原评分顺序，禁止从已舍入均值做逆运算。 */
    Data rebuild(Data baseline, DatasetCheckSource source, DatasetBuildPlan plan,
                 FeatureRevisions current) throws InterruptedException {
        var nextItems = reuse(baseline.items(), items, changedItems);
        var nextUsers = reuse(baseline.users(), users, changedUsers);
        var required = new BitSet();
        source.verifiedRatings(row -> {
            if (changedItems.contains(row.itemId()) || changedUsers.contains(row.userId())) required.set(row.rowNo());
        });
        // 双侧都受影响的行只读一次。按原行号递增取数，并拒绝缺行或意外行。
        var ids = required.stream().iterator();
        while (ids.hasNext()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var numbers = new ArrayList<Integer>();
            while (ids.hasNext() && numbers.size() < 2000) numbers.add(ids.nextInt());
            var page = source.dictionary().affectedSamples(plan.datasetId(), plan.cutoff(), numbers.toArray(Integer[]::new));
            require(page.size() == numbers.size());
            for (int i = 0; i < page.size(); i++) {
                var original = page.get(i);
                require(original.rowNo() == numbers.get(i));
                var row = current.apply(original);
                if (row == null) continue;
                if (changedItems.contains(row.itemId())) nextItems.get(row.itemId()).add(row.rating());
                if (changedUsers.contains(row.userId())) nextUsers.get(row.userId()).addUser(row);
            }
        }
        org.slf4j.LoggerFactory.getLogger(RatingDelta.class).info("增量聚合回读评分行数={}", required.cardinality());
        items.forEach((id, count) -> require(nextItems.get(id).count() == count));
        users.forEach((id, count) -> require(nextUsers.get(id).count() == count));
        return new Data(rows, nextItems, nextUsers, hot());
    }

    private static Map<Long,Stats> reuse(Map<Long,Stats> base, Map<Long,Integer> counts, Set<Long> changed) {
        var next = new TreeMap<Long,Stats>();
        counts.keySet().forEach(id -> next.put(id, changed.contains(id) ? new Stats() : base.get(id)));
        return next;
    }
}
