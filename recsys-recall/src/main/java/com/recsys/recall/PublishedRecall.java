package com.recsys.recall;

import com.pgvector.PGvector;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import com.recsys.recall.persistence.mapper.derived.PublishedRecallMapper;
import com.recsys.recall.persistence.mapper.derived.SemanticCodeMapper;
import com.recsys.recall.persistence.model.SemanticCode;
import com.recsys.recall.persistence.model.VectorMatch;
import org.apache.ibatis.session.ResultHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/** 四路召回和预排读取同一不可变发布，语义长短期向量独立选版。 */
@Component
@Primary
@ConditionalOnProperty(name = "recsys.recall-bundle.enabled", havingValue = "true")
public final class PublishedRecall implements EmbeddingMapper, SemanticCodeMapper {
    public static final int MAX_MIND_INTERESTS = 128;
    private static final int MAX_MIND_BATCH_ROWS = 8192;

    private final EmbeddingMapper embeddings;
    private final PublishedRecallMapper index;
    private final RecallArtifacts artifacts;
    private final String bundle;
    private final String model;

    /** 挂载清单和物理索引必须一致。启用内容向量时还须核对训练集和范围。 */
    public PublishedRecall(@Qualifier("embeddingMapper") EmbeddingMapper embeddings, PublishedRecallMapper index,
                           Optional<PublishedVectorIndex> vectors,
                           @Value("${recsys.recall-bundle.directory}") String directory,
                           @Value("${recsys.recall-bundle.sha256}") String bundle) throws IOException {
        this.embeddings = embeddings;
        this.index = index;
        this.artifacts = new RecallArtifacts(Path.of(directory), bundle);
        this.bundle = bundle;
        this.model = index.version(bundle, artifacts.scope(), artifacts.dataset());
        if (model == null || vectors.filter(v -> !v.revision().scope().equals(artifacts.scope())
                || !v.revision().dataset().equals(artifacts.dataset())).isPresent()) {
            throw new IllegalStateException("召回索引未发布或输入版本不一致");
        }
    }

    /** 可选的启动预热。串行使用已发布物品，丢弃查询结果，不生成请求、画像或曝光。 */
    @org.springframework.beans.factory.annotation.Autowired
    void warmIndexes(@Value("${recsys.recall-bundle.warmup:false}") boolean enabled) {
        if (!enabled) return;
        var log = org.slf4j.LoggerFactory.getLogger(PublishedRecall.class);
        long start = System.nanoTime();
        try {
            for (String kind : List.of("tower", "graph", "mind")) {
                var samples = new java.util.ArrayList<PGvector>();
                for (String raw : index.sampleVectors(bundle, kind)) samples.add(new PGvector(raw));
                if (samples.isEmpty()) throw new IllegalStateException("物品向量缺失");
                var rows = "mind".equals(kind) ? index.nearestMindBatch(bundle, samples, 50)
                        : index.nearest(bundle, kind, samples.getFirst(), 200);
                if (rows.isEmpty()) throw new IllegalStateException("近邻不可读");
            }
            var codes = index.sampleCodes(bundle);
            var matches = tigerPrefixes(codes.stream().map(SemanticCode::codes).toList());
            if (matches.isEmpty() || matches.stream().anyMatch(List::isEmpty)) {
                throw new IllegalStateException("语义码不可读");
            }
            log.info("召回索引预热完成 elapsedMs={}", (System.nanoTime() - start) / 1_000_000);
        } catch (Exception failure) {
            // 预热不参与准入，瞬时故障沿用各路独立降级，避免把一路异常扩大为启动失败。
            log.warn("召回索引预热未完成 cause={}", failure.getClass().getSimpleName());
        }
    }

    public RecallArtifacts artifacts() { return artifacts; }
    public String model() { return model; }

    // 两个旧语义 API 与本包无关。启用版本化内容向量时召回器直接读 PublishedVectorIndex。
    @Override public List<String> userEmbedding(long userId) { return embeddings.userEmbedding(userId); }
    @Override public List<VectorMatch> nearestItems(PGvector vector, int limit) { return embeddings.nearestItems(vector, limit); }

    @Override public List<String> graphUserEmbedding(String version, long userId) {
        return model.equals(version) ? index.profile(bundle, userId) : List.of();
    }
    @Override public List<VectorMatch> nearestGraphItems(PGvector vector, String version, int limit) {
        return model.equals(version) ? index.nearest(bundle, "graph", vector, limit) : List.of();
    }
    @Override public List<VectorMatch> nearestMultiInterestItems(PGvector vector, String version, int limit) {
        return model.equals(version) ? index.nearest(bundle, "mind", vector, limit) : List.of();
    }

    /** 按兴趣输入顺序消费各自的近邻。大配额沿用逐次读取，限制批量结果集占用。 */
    public void forEachMindMatch(List<PGvector> vectors, String version, int limit, Consumer<VectorMatch> accept) {
        if (!model.equals(version) || vectors.isEmpty() || limit <= 0) return;
        if (vectors.size() > 1 && vectors.size() <= MAX_MIND_INTERESTS
                && (long) vectors.size() * limit <= MAX_MIND_BATCH_ROWS) {
            index.nearestMindBatch(bundle, vectors, limit).forEach(accept);
            return;
        }
        for (var vector : vectors) {
            nearestMultiInterestItems(vector, version, limit).forEach(accept);
        }
    }

    @Override public List<VectorMatch> nearestTowerItems(PGvector vector, int limit) {
        return index.nearest(bundle, "tower", vector, limit);
    }
    @Override public List<VectorMatch> scoreTowerItems(PGvector vector, Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : index.scores(bundle, vector, ids);
    }
    @Override public List<SemanticCode> codesForItems(Long[] ids) { return index.codes(bundle, ids); }
    @Override public void candidatesForCodes(Integer[] codes, ResultHandler<SemanticCode> handler) {
        index.candidates(bundle, codes, handler);
    }
    @Override public List<Long> matchingThreeLevels(int c0, int c1, int c2) { return index.prefix(bundle, c0, c1, c2); }
    @Override public List<Long> matchingTwoLevels(int c0, int c1) { return index.prefix(bundle, c0, c1, null); }
    @Override public List<Long> matchingFirstLevel(int c0) { return index.prefix(bundle, c0, null, null); }

    /** 批次分段限制绑定参数数量，未命中的路径保留空位。 */
    public List<List<Long>> tigerPrefixes(List<int[]> beams) {
        List<List<Long>> matches = new java.util.ArrayList<>(beams.size());
        for (int i = 0; i < beams.size(); i++) matches.add(new java.util.ArrayList<>());
        final int batchSize = 64;
        for (int i = 0; i < beams.size(); i += batchSize) {
            var batch = beams.subList(i, Math.min(i + batchSize, beams.size())).stream()
                    .map(code -> new PublishedRecallMapper.Prefix(code[0], code[1], code[2])).toList();
            for (var row : index.prefixBatch(bundle, batch)) matches.get(i + row.beam()).add(row.itemId());
        }
        return matches;
    }
}
