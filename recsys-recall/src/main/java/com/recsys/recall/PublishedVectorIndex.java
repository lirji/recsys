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
    public PublishedVectorIndex(PublishedVectorMapper mapper, EmbeddingClient client,
                                @Value("${recsys.vectors.scope}") String scope,
                                @Value("${recsys.vectors.dataset}") String dataset,
                                @Value("${recsys.vectors.cutoff-seconds}") long cutoff,
                                @Value("${recsys.vectors.version}") String version) {
        this.revision = VectorRevision.of(scope, dataset, cutoff, client);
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

    /** 对零向量及异常向量拒绝发起近邻查询。 */
    public List<RecallItem> byQuery(String text, int limit) {
        float[] values = client.embedText(text);
        if (values == null || values.length != 768) return List.of();
        double norm = 0;
        for (float value : values) norm += (double) value * value;
        if (!Double.isFinite(norm) || norm <= 0) return List.of();
        return mapper.byQuery(revision, new PGvector(values), limit).stream()
                .map(m -> m.toRecallItem(RecallChannel.SEMANTIC)).toList();
    }

    public int hasProfile(long user) { return mapper.hasProfile(revision, user); }

    public List<VectorMatch> affinity(long user, Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : mapper.affinity(revision, user, ids);
    }

    public List<PublishedVectorMapper.Row> items(Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : mapper.items(revision, ids);
    }
}
