package com.recsys.recall;

import com.pgvector.PGvector;
import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper;
import com.recsys.recall.persistence.model.VectorMatch;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;

/** 每个进程绑定同一版用户、物品和查询编码器，异常时不退回其他空间的向量。 */
@Component
@ConditionalOnProperty(name = "recsys.vectors.enabled", havingValue = "true")
public final class PublishedVectorIndex {
    private final VectorRevision revision;
    private final PublishedVectorMapper mapper;
    private final EmbeddingClient client;

    /** 启动即拒绝空间不符或未发布的索引，关闭开关才允许旧路径。 */
    public PublishedVectorIndex(PublishedVectorMapper mapper, @org.springframework.lang.Nullable EmbeddingClient client,
                                @Value("${recsys.vectors.scope}") String scope,
                                @Value("${recsys.vectors.dataset}") String dataset,
                                @Value("${recsys.vectors.cutoff-seconds}") long cutoff,
                                @Value("${recsys.vectors.version}") String version) {
        // 未装配在线编码器时，只接受精确固定的公开目录空间。查询文本不允许离开本机。
        this.revision = client == null ? VectorRevision.publicMovies(scope) : VectorRevision.of(scope, dataset, cutoff, client);
        if (!revision.dataset().equals(dataset) || revision.cutoffSeconds() != cutoff) {
            throw new IllegalStateException("公开目录与向量版本不匹配");
        }
        if (!revision.version().equals(version) || !mapper.ready(revision)) {
            throw new IllegalStateException("向量索引未就绪或版本不匹配");
        }
        this.mapper = mapper;
        this.client = client;
    }

    public VectorRevision revision() { return revision; }

    /** 画像不存在时返回空，保留冷启动选择权。 */
    public List<RecallItem> byUser(long user, int limit) {
        return mapper.byUser(revision, user, limit).stream().map(m -> m.toRecallItem(RecallChannel.VECTOR)).toList();
    }

    /** 动态向量只能在生成它的版本和用户下检索，仍计入 VECTOR 通道。 */
    public List<RecallItem> byProfile(long user, com.recsys.common.recall.RequestVector profile, int limit) {
        var vector = new PGvector(profile.valuesFor(user, revision.version()));
        return mapper.byQuery(revision, vector, limit).stream()
                .map(m -> m.toRecallItem(RecallChannel.VECTOR)).toList();
    }

    /** 版本化查询的编码器独立绑定，不能靠默认客户端的能力推定其可用于试跑。 */
    public boolean localOnly() { return client != null && client.localOnly(); }

    /** 对零向量及异常向量拒绝发起近邻查询。 */
    public List<RecallItem> byQuery(String text, int limit) {
        if (client == null) return List.of();
        float[] values = client.embedText(text);
        if (values == null || values.length != 768) return List.of();
        double norm = 0;
        for (float value : values) norm += (double) value * value;
        if (!Double.isFinite(norm) || norm <= 0) return List.of();
        return mapper.byQuery(revision, new PGvector(values), limit).stream()
                .map(m -> m.toRecallItem(RecallChannel.SEMANTIC)).toList();
    }

    /** 本人检索禁止将原文交给网络客户端。非本地、错代、零向量和索引失效均按通道故障处理。 */
    public List<RecallItem> byLocalQuery(String text, int limit, String scope, String dataset, double minimum) {
        if (text == null || text.isBlank() || text.length() > 128 || limit < 1 || limit > 512
                || !Double.isFinite(minimum) || minimum < 0 || minimum > 1) {
            throw new IllegalArgumentException("语义查询参数无效");
        }
        if (client == null || !client.localOnly() || !revision.dataset().equals(dataset) || !revision.scope().equals(scope)
                || !mapper.ready(revision)) throw new IllegalStateException("本地检索未准入");
        var rows = byQuery(text, limit);
        if (rows.isEmpty() || rows.stream().anyMatch(r -> r.itemId() <= 0 || !Double.isFinite(r.recallScore())
                || Math.abs(r.recallScore()) > 1.00001)) throw new IllegalStateException("当前语义检索不可用");
        return rows.stream().filter(r -> r.recallScore() >= minimum)
                .sorted(java.util.Comparator.comparingDouble(RecallItem::recallScore).reversed()
                        .thenComparingLong(RecallItem::itemId)).toList();
    }

    public int hasProfile(long user) { return mapper.hasProfile(revision, user); }

    public List<VectorMatch> affinity(long user, Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : mapper.affinity(revision, user, ids);
    }

    public List<PublishedVectorMapper.Row> items(Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : mapper.items(revision, ids);
    }
}
