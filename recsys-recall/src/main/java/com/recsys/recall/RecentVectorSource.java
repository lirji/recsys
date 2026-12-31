package com.recsys.recall;

import com.pgvector.PGvector;
import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.common.personal.PersonalStreams;
import com.recsys.common.recall.RequestVector;
import com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** 仅用于本地普通推荐。每次请求读已提交反馈，动态画像不持久化、不跨请求缓存。 */
@Component
@ConditionalOnProperty(name = "recsys.vectors.recent", havingValue = "true")
public final class RecentVectorSource {
    static final int MAX_ITEMS = 20;
    static final double HALF_LIFE_SECONDS = 86400;
    private final RecallInputMapper inputs;
    private final PublishedVectorMapper vectors;
    private final VectorRevision revision;
    private final MeterRegistry meters;
    // 实时读取不排队，为原有召回保留连接；过载时只走已发布的长期画像。
    private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(4);

    /** 只有本地公开目录和普通行为库允许合并。本人试点有独立授权及撤销流程。 */
    public RecentVectorSource(RecallInputMapper inputs, PublishedVectorMapper vectors, PublishedVectorIndex index,
                              MeterRegistry meters, @Value("${recsys.personal.enabled:false}") boolean personal) {
        this.inputs = inputs;
        this.vectors = vectors;
        this.revision = index.revision();
        this.meters = meters;
        if (personal || !VectorRevision.publicMovies("local48").equals(revision)) {
            throw new IllegalStateException("近期向量仅支持本地公开目录普通推荐");
        }
    }

    /** 点击、点赞和合格评分按反馈策略赋权，每天衰减一半。读取异常沿用固定画像。 */
    public RequestVector resolve(long user) {
        if (user <= 0 || Thread.currentThread().isInterrupted()) return null;
        if (!permits.tryAcquire()) {
            meters.counter("recsys.vector.recent", "outcome", "busy").increment();
            return null;
        }
        try {
            var weights = new ArrayList<PublishedVectorMapper.Weight>();
            for (var row : inputs.vectorSignals(user, PersonalStreams.PREFIX)) {
                double weight = FeedbackPolicy.interestWeight(ActionType.valueOf(row.action()), row.value());
                if (weight <= 0) continue;
                weights.add(new PublishedVectorMapper.Weight(row.itemId(),
                        weight * Math.pow(0.5, row.ageSeconds() / HALF_LIFE_SECONDS)));
                if (weights.size() == MAX_ITEMS) break;
            }
            if (weights.isEmpty() || Thread.currentThread().isInterrupted()) return null;
            var profile = vectors.blend(revision, user, weights);
            if (profile == null) return null;
            var result = new RequestVector(user, revision.version(), new PGvector(profile).toArray());
            meters.counter("recsys.vector.recent", "outcome", "applied").increment();
            return result;
        } catch (Exception failure) {
            meters.counter("recsys.vector.recent", "outcome", "unavailable").increment();
            return null;
        } finally {
            permits.release();
        }
    }

    /** 搜索加权与并行召回使用同一份请求快照。查询失败时保留原相关性排序。 */
    public Map<Long, Double> affinity(long user, RequestVector profile, Collection<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        var query = new PGvector(profile.valuesFor(user, revision.version()));
        try {
            var result = new HashMap<Long, Double>();
            for (var row : vectors.requestAffinity(revision, query, ids)) result.put(row.itemId(), row.score());
            return result;
        } catch (RuntimeException failure) {
            meters.counter("recsys.vector.recent", "outcome", "affinity_unavailable").increment();
            return Map.of();
        }
    }
}
