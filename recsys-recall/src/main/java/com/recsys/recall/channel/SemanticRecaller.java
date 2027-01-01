package com.recsys.recall.channel;

import com.pgvector.PGvector;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.PublishedVectorIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 语义 query 召回:把一段文本向量化后在 {@code item_embedding} 做余弦最近邻。
 *
 * <p>query 来源:
 * <ul>
 *   <li>显式:{@code ctx.params["query"]}(如搜索场景传入);</li>
 *   <li>隐式(无 query):用该用户近期正反馈物品的标题拼成"伪 query",表达近期兴趣。</li>
 * </ul>
 *
 * <p>与 {@link VectorRecaller} 的区别:Vector 路用离线聚合的 user_embedding(长期画像),
 * Semantic 路按 query/近期标题实时向量化(即时意图),两路互补。
 *
 * <p>依赖在线 {@link EmbeddingClient}(Gemini,受免费配额限制),用 ObjectProvider 可选注入;
 * 客户端缺失/调用失败/无 query → 返回空,优雅降级不阻塞链路。
 */
@Component
public class SemanticRecaller implements ChannelRecaller {

    private static final Logger log = LoggerFactory.getLogger(SemanticRecaller.class);

    private final EmbeddingMapper mapper;                 // item_embedding 向量 ANN(派生读模型,非 item 表,不切)
    private final ItemCatalogReader itemCatalog;     // #3:伪 query 取近期标题的 item 读经此 seam(db|replica)
    private final ObjectProvider<EmbeddingClient> embeddingProvider;
    private final RecallProperties props;
    private PublishedVectorIndex published;

    /** 仅显式启用且通过启动核验的版本可以取代旧索引。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void bindPublished(PublishedVectorIndex index) { this.published = index; }

    public SemanticRecaller(EmbeddingMapper mapper,   // #3:item_embedding ANN 走派生库
                            ItemCatalogReader itemCatalog,
                            ObjectProvider<EmbeddingClient> embeddingProvider,
                            RecallProperties props) {
        this.mapper = mapper;
        this.itemCatalog = itemCatalog;
        this.embeddingProvider = embeddingProvider;
        this.props = props;
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.SEMANTIC;
    }

    public static final String LOCAL_ONLY = "semantic-local-only";

    /** 试跑既不能外发显式查询，也不能外发根据用户历史生成的伪查询。 */
    public boolean supportsPreview() { return local(embeddingProvider.getIfAvailable()); }

    private boolean local(EmbeddingClient client) {
        return client != null && (published == null ? client.localOnly() : published.localOnly());
    }

    @Override
    public List<RecallItem> recall(RecallContext ctx) {
        EmbeddingClient embedding = embeddingProvider.getIfAvailable();
        if (embedding == null || ctx.params().containsKey(LOCAL_ONLY) && !local(embedding)) {
            return List.of();
        }
        String query = resolveQuery(ctx);
        if (query == null || query.isBlank()) {
            return List.of();
        }
        try {
            if (published != null) return published.byQuery(query, props.getQuota().getSemantic());
            float[] vec = embedding.embedText(query);
            if (vec == null || vec.length == 0) {
                return List.of();
            }
            int limit = props.getQuota().getSemantic();
            PGvector pv = new PGvector(vec);
            return mapper.nearestItems(pv, limit).stream()
                    .map(row -> row.toRecallItem(RecallChannel.SEMANTIC)).collect(Collectors.toList());
        } catch (Exception e) {
            log.warn("语义召回失败，降级返回空 type={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 显式 query 优先;否则用近期正反馈物品标题拼伪 query。 */
    private String resolveQuery(RecallContext ctx) {
        String explicit = ctx.params().get("query");
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        List<String> titles = itemCatalog.recentTitles(ctx.userId(), 10);
        if (titles.isEmpty()) {
            return null;
        }
        return String.join(" ", titles);
    }
}
