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

/** 四路召回和预排读取同一不可变发布，语义长短期向量独立选版。 */
@Component
@Primary
@ConditionalOnProperty(name = "recsys.recall-bundle.enabled", havingValue = "true")
public final class PublishedRecall implements EmbeddingMapper, SemanticCodeMapper {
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
}
