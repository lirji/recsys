package com.recsys.recall.channel;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 热门召回:兜底/冷启动路在明确资源预算内逐级取数，依赖均不可用时返回空:
 * <ol>
 *   <li>实时热门 {@code recall:rt_hot}(Flink 流作业近实时更新,反映"此刻在热什么");</li>
 *   <li>离线热门 {@code recall:hot}(HotJob T+1 物化);</li>
 *   <li>单飞查 item 表 popularity Top-N。</li>
 * </ol>
 * 实时优先体现"实时特征生效";流作业没跑时自动回落离线；故障与过载受C20预算保护。
 */
@Component
public class HotRecaller implements ChannelRecaller {

    private final StringRedisTemplate redis;
    private final ItemCatalogReader itemCatalog;   // #3:热路径 item 读经此 seam(db 直读 item / replica 读 item_local)
    private final RecallProperties props;
    private final String realtimeKey;
    private final String realtimeNamespace;
    private final HotReadBudget budget;
    private String publishedHot;

    /** 试点期间只查固定代榜单，不混入旧实时榜或旧离线榜。 */
    @org.springframework.beans.factory.annotation.Autowired
    public void bindRelease(@org.springframework.beans.factory.annotation.Value("${recsys.feature.release:}") String id,
                            @org.springframework.beans.factory.annotation.Value("${recsys.feedback.policy:legacy}") String policy) {
        String prefix = com.recsys.common.constant.FeatureRelease.checkedPrefix(id, policy, key -> redis.opsForValue().get(key));
        publishedHot = prefix.isEmpty() ? null : prefix + RedisKeys.HOT_RECALL;
    }

    public HotRecaller(StringRedisTemplate redis, ItemCatalogReader itemCatalog, RecallProperties props) {
        this(redis, itemCatalog, props, "");
    }

    /** 新投影只在运维显式选择namespace后参与在线召回，默认保留原读路径。 */
    public HotRecaller(StringRedisTemplate redis, ItemCatalogReader itemCatalog, RecallProperties props,
                       @org.springframework.beans.factory.annotation.Value("${recsys.streaming.namespace:}") String namespace) {
        this(redis, itemCatalog, props, namespace, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    /** 运行时复用应用指标；资源由本Spring组件持有并在退出时关闭。 */
    @org.springframework.beans.factory.annotation.Autowired
    public HotRecaller(StringRedisTemplate redis, ItemCatalogReader itemCatalog, RecallProperties props,
                       @org.springframework.beans.factory.annotation.Value("${recsys.streaming.namespace:}") String namespace,
                       org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        this(redis, itemCatalog, props, namespace, meters.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new));
    }

    public HotRecaller(StringRedisTemplate redis, ItemCatalogReader itemCatalog, RecallProperties props, String namespace,
                       io.micrometer.core.instrument.MeterRegistry meters) {
        this.redis = redis;
        this.itemCatalog = itemCatalog;
        this.props = props;
        this.realtimeNamespace = namespace;
        this.realtimeKey = RedisKeys.realtimeHot(namespace);
        this.budget = new HotReadBudget(props.getCacheBudget(), meters);
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.HOT;
    }

    private String identity = "";

    /** 新严格模式须显式绑定作业指纹。仅指定命名空间的老部署保留原契约。 */
    @org.springframework.beans.factory.annotation.Autowired
    void bindIdentity(@org.springframework.beans.factory.annotation.Value("${recsys.streaming.identity:}") String value) {
        identity = RealtimeWindow.check(realtimeNamespace, value);
    }

    /** 严格模式需与另一条通道共享本请求的窗口，不能跨请求合并读取。 */
    public boolean pinsWindow() {
        return !identity.isEmpty() && publishedHot == null;
    }

    @Override
    public List<RecallItem> recall(RecallContext ctx) {
        return recall(ctx, new RealtimeWindow());
    }

    /** 使用本次召回独占的窗口选择器。 */
    public List<RecallItem> recall(RecallContext ctx, RealtimeWindow window) {
        int limit = props.getQuota().getHot();
        return budget.read(limit, () -> redisHot(limit, window), () -> publishedHot == null ? fromDb(limit) : List.of());
    }

    /** 同一实例只持有一个固定代榜单，不读取用户、场景和查询。只在现有两组隔离线程中执行外部 I/O。 */
    public final List<RecallItem> sharedHot(long deadline) throws InterruptedException,
            java.util.concurrent.TimeoutException,java.util.concurrent.ExecutionException {
        int limit=props.getQuota().getHot();
        return budget.shared(limit,()->redisHot(limit, new RealtimeWindow()),()->{
            // 已发布榜单必须非空，读取失败禁止穿透到旧目录或报告合法空池。
            if(publishedHot!=null) throw new IllegalStateException("已发布热门榜不可用");
            return fromDb(limit);
        },deadline);
    }

    private List<RecallItem> redisHot(int limit, RealtimeWindow window) {
        if (publishedHot != null) return fromRedis(publishedHot, limit);
        if (pinsWindow()) {
            var rows = window.read(redis, realtimeNamespace, identity, realtimeKey, limit);
            if (rows.isEmpty()) return fromRedis(RedisKeys.HOT_RECALL, limit);
            var items = new ArrayList<RecallItem>();
            for (int i = 0; i < rows.size(); i += 2)
                items.add(new RecallItem(Long.parseLong(rows.get(i)), Double.parseDouble(rows.get(i + 1)), RecallChannel.HOT));
            return items;
        }
        List<RecallItem> realtime = fromRedis(realtimeKey, limit);
        return realtime.isEmpty() ? fromRedis(RedisKeys.HOT_RECALL, limit) : realtime;
    }

    @jakarta.annotation.PreDestroy
    public void close() { budget.close(); }

    private List<RecallItem> fromRedis(String key, int limit) {
        Set<ZSetOperations.TypedTuple<String>> hot =
                redis.opsForZSet().reverseRangeWithScores(key, 0, limit - 1);
        if (hot == null || hot.isEmpty()) {
            return List.of();
        }
        List<RecallItem> out = new ArrayList<>(hot.size());
        for (var t : hot) {
            if (t.getValue() == null) {
                continue;
            }
            out.add(new RecallItem(Long.parseLong(t.getValue()),
                    t.getScore() == null ? 0 : t.getScore(), RecallChannel.HOT));
        }
        return out;
    }

    private List<RecallItem> fromDb(int limit) {
        List<RecallItem> out = new ArrayList<>();
        for (ItemCatalogReader.ScoredId s : itemCatalog.hotByPopularity(limit)) {
            out.add(new RecallItem(s.itemId(), s.score(), RecallChannel.HOT));
        }
        return out;
    }
}
