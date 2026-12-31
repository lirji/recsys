package com.recsys.recall.channel;

import com.pgvector.PGvector;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.PublishedVectorIndex;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 向量召回:取 user_embedding 中该用户的向量,在 item_embedding 中找余弦最近邻。
 * 用户无向量(新用户/冷启动)时返回空,交由热门/标签兜底。
 *
 * <p><b>熔断(E7)</b>:pgvector ANN 是重外呼,pg 宕机时若每请求都等到召回超时,会拖垮整条链路。
 * 用 Resilience4j 熔断器 {@code pgvector-recall} 包住 {@link #recall}——连续失败率超阈值即打开,
 * 后续请求<b>快速失败</b>到 {@link #recallFallback}(返回空,其它召回路兜底),半开后自动探测恢复。
 * 范式同 embedding 的 {@code GeminiEmbeddingClient};可同法套到 SEMANTIC/TWO_TOWER 等 pgvector 路。
 */
@Component
public class VectorRecaller implements ChannelRecaller {

    private static final Logger log = LoggerFactory.getLogger(VectorRecaller.class);

    private final EmbeddingMapper mapper;
    private final RecallProperties props;
    private PublishedVectorIndex published;

    /** 仅显式启用且通过启动核验的版本可以取代旧索引。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void bindPublished(PublishedVectorIndex index) { this.published = index; }

    public VectorRecaller(EmbeddingMapper mapper, RecallProperties props) {   // #3:向量读走派生库(默认 recsys)
        this.mapper = mapper;
        this.props = props;
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.VECTOR;
    }

    @Override
    @CircuitBreaker(name = "pgvector-recall", fallbackMethod = "recallFallback")
    public List<RecallItem> recall(RecallContext ctx) {
        if (published != null) {
            int limit = props.getQuota().getVector();
            return ctx.requestVector() == null ? published.byUser(ctx.userId(), limit)
                    : published.byProfile(ctx.userId(), ctx.requestVector(), limit);
        }
        float[] userVec = loadUserVector(ctx.userId());
        if (userVec == null) {
            return List.of();
        }
        int limit = props.getQuota().getVector();
        PGvector pv = new PGvector(userVec);
        // <=> 余弦距离;sim = 1 - 距离
        return mapper.nearestItems(pv, limit).stream()
                    .map(row -> row.toRecallItem(RecallChannel.VECTOR)).collect(Collectors.toList());
    }

    /** 熔断打开 / ANN 异常时的兜底:返回空,交由其它召回路(HOT 等)补齐。 */
    @SuppressWarnings("unused")
    private List<RecallItem> recallFallback(RecallContext ctx, Throwable t) {
        log.warn("VECTOR 召回熔断/失败 user={},本次返回空(其它路兜底): {}", ctx.userId(), t.toString());
        return List.of();
    }

    /**
     * 读用户向量。JDBC 未注册 pgvector 类型时,{@code rs.getObject} 对 vector 列返回 PGobject、强转
     * PGvector 必抛 ClassCastException —— 旧写法每次都先抛异常再走文本兜底(多一次查询 + 异常开销)。
     * 全仓未注册该类型,故直接查 {@code ::text} 一次到位,免去必然失败的 getObject 尝试。
     */
    private float[] loadUserVector(long userId) {
        List<String> rows = mapper.userEmbedding(userId);
        if (rows.isEmpty() || rows.get(0) == null) {
            return null;
        }
        String s = rows.get(0).replace("[", "").replace("]", "");
        String[] parts = s.split(",");
        float[] v = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            v[i] = Float.parseFloat(parts[i].trim());
        }
        return v;
    }
}
