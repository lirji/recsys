package com.recsys.recengine;

import com.recsys.recall.PublishedVectorIndex;
import com.recsys.recengine.persistence.mapper.derived.EngineEmbeddingMapper;
import org.apache.ibatis.executor.result.DefaultResultContext;
import org.apache.ibatis.session.ResultHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;

/** 冷启动、个性化与多样性重排共用召回端已核对的版本。广告仍由广告域单独核准。 */
@Component
@Primary
@ConditionalOnProperty(name = "recsys.vectors.enabled", havingValue = "true")
final class PublishedEngineVectors implements EngineEmbeddingMapper {
    private final PublishedVectorIndex index;

    PublishedEngineVectors(PublishedVectorIndex index) { this.index = index; }

    @Override public int userEmbeddingCount(long userId) { return index.hasProfile(userId); }

    @Override public List<Affinity> affinities(long userId, Collection<Long> ids) {
        return index.affinity(userId, ids).stream().map(row -> new Affinity(row.itemId(), row.score())).toList();
    }

    /** 保留既有 ResultHandler 的早停约定。 */
    @Override public void itemVectors(Collection<Long> ids, ResultHandler<ItemVector> handler) {
        var context = new DefaultResultContext<ItemVector>();
        for (var row : index.items(ids)) {
            context.nextResultObject(new ItemVector(row.itemId(), row.embedding()));
            handler.handleResult(context);
            if (context.isStopped()) break;
        }
    }
}
