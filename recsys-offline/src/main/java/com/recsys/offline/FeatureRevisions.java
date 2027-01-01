package com.recsys.offline;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Revision;

import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import java.util.HexFormat;
import java.util.Map;

/** 消费一次冻结评分流。跨批次保留删除上界，订正只作用于同一批次的原始行。 */
final class FeatureRevisions {
    private final Map<Long, Long> users = new HashMap<>();
    private final Map<Long, Long> items = new HashMap<>();
    private final Map<Integer, Revision> corrections = new HashMap<>();
    private final Set<Long> affectedUsers = new HashSet<>();
    private final Set<Long> affectedItems = new HashSet<>();
    private int inspected;

    /** 原有独立构建不引用运行账，保持原评分口径。 */
    FeatureRevisions() {}

    /** 每次遍历独立消费订正目标，防止第二次读取漏掉已验证的订正。 */
    FeatureRevisions copy() {
        var copy = new FeatureRevisions();
        copy.users.putAll(users);
        copy.items.putAll(items);
        copy.corrections.putAll(corrections);
        return copy;
    }

    /** 每页校验连续性。摘要包含所有修订，即便订正尚不可见或属于另一批次。 */
    static FeatureRevisions read(FeatureGenerationMapper mapper, DatasetBuildPlan plan,
                                 long watermark, StringBuilder offsets) throws Exception {
        // 只有显式零水位才允许空流，未知水位不可当成没有删除。
        check(watermark >= 0);
        var result = new FeatureRevisions();
        var digest = MessageDigest.getInstance("SHA-256");
        long after = 0;
        while (after < watermark) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var page = mapper.revisions(plan.scope(), after, watermark);
            check(!page.isEmpty());
            for (var change : page) {
                after++;
                check(change.sourceRevision() == after && after <= watermark);
                digest.update(ReleaseAuditPlan.JSON.writeValueAsBytes(change));
                digest.update((byte) '\n');
                result.accept(change, plan.datasetId(), plan.cutoff() * 1000L);
            }
        }
        if (watermark > 0) offsets.append("|revisions-v1|").append(watermark)
                .append('|').append(HexFormat.of().formatHex(digest.digest()));
        return result;
    }

    /** 当前删除优先于历史回放；订正按决策时刻可见的最大修订号取值。 */
    void accept(Revision change, String dataset, long cutoffMs) {
        switch (change.entity()) {
            case "USER" -> users.merge(change.entityRef(), change.eventMs(), Math::max);
            case "ITEM" -> items.merge(change.entityRef(), change.eventMs(), Math::max);
            case "RATING" -> {
                if (!dataset.equals(change.datasetId()) || change.availableMs() > cutoffMs) return;
                int row = Math.toIntExact(change.entityRef());
                var previous = corrections.put(row, change);
                check(previous == null || (previous.eventMs() == change.eventMs()
                        && previous.sourceRevision() < change.sourceRevision()));
            }
            default -> throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    /** 先验证订正指向原事件，再按双方删除上界过滤。禁止把订正时间当作新的行为时间。 */
    Sample apply(Sample row) {
        inspected++;
        long event = Math.multiplyExact(row.eventSeconds(), 1000L);
        var correction = corrections.remove(row.rowNo());
        check(correction == null || correction.eventMs() == event);
        if (event <= users.getOrDefault(row.userId(), -1L) || event <= items.getOrDefault(row.itemId(), -1L)) {
            // 一次删除可能同时清空另一侧的全部评分，复验范围必须包含双方。
            affectedUsers.add(row.userId());
            affectedItems.add(row.itemId());
            return null;
        }
        if (correction == null) return row;
        return new Sample(row.rowNo(), row.userId(), row.itemId(), correction.halfStars() / 2.0,
                row.category(), row.eventSeconds());
    }

    /** 直接删除请求即便没有匹配行也要核验。截点内仍有贡献的实体由常规逐字段对照覆盖。 */
    Stream<String> absentKeys(DatasetFeaturesJob.Data data) {
        return Stream.concat(
                Stream.concat(users.keySet().stream(), affectedUsers.stream()).distinct()
                        .filter(id -> !data.users().containsKey(id)).map(RedisKeys::userFeature),
                Stream.concat(items.keySet().stream(), affectedItems.stream()).distinct()
                        .filter(id -> !data.items().containsKey(id)).map(RedisKeys::itemFeature));
    }

    /** 对照过滤前的行数，缺失的订正目标不可静默丢弃。 */
    void verify(int expected) {
        check(inspected == expected && corrections.isEmpty());
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
