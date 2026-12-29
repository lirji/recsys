package com.recsys.recall.channel;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.RecallProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Swing i2i 召回:与 {@link I2iRecaller} 同构,但读 Redis {@code swing:{itemId}} 倒排。
 *
 * <p>Swing 相似度对"被很多重叠用户共同点击"的物品对加更强惩罚,比 ItemCF 更抗热门污染,
 * 召回更聚焦小众强相关。倒排由离线 {@code swing} 作业生成,为空时该路返回空。
 */
@Component
public class SwingRecaller implements ChannelRecaller {

    private static final Logger log = LoggerFactory.getLogger(SwingRecaller.class);

    private final RecentPositiveItemsSource recentItemsSource;
    private final StringRedisTemplate redis;
    private final RecallProperties props;

    private String readPrefix = "";

    /** 进程绑定一次。未构建本路的版本按缺失处理，不能混入同名旧键。 */
    @org.springframework.beans.factory.annotation.Autowired
    public void bindRelease(@org.springframework.beans.factory.annotation.Value("${recsys.feature.release:}") String id,
                            @org.springframework.beans.factory.annotation.Value("${recsys.feedback.policy:legacy}") String policy) {
        readPrefix = com.recsys.common.constant.FeatureRelease.checkedPrefix(id, policy,
                key -> redis.opsForValue().get(key));
    }

    public SwingRecaller(RecentPositiveItemsSource recentItemsSource, StringRedisTemplate redis, RecallProperties props) {
        this.recentItemsSource = recentItemsSource;
        this.redis = redis;
        this.props = props;
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.SWING;
    }

    @Override
    public List<RecallItem> recall(RecallContext ctx) {
        List<Long> seeds = seeds(ctx, props.getQuota().getI2iSeed());
        if (seeds.isEmpty()) {
            return List.of();
        }
        int perSeed = Math.max(5, props.getQuota().getSwing() / seeds.size());
        Map<Long, Double> best = new LinkedHashMap<>();
        for (long seed : seeds) {
            Set<ZSetOperations.TypedTuple<String>> sims =
                    redis.opsForZSet().reverseRangeWithScores(readPrefix + RedisKeys.swing(seed), 0, perSeed - 1);
            if (sims == null) {
                continue;
            }
            for (var t : sims) {
                if (t.getValue() == null) {
                    continue;
                }
                long simItem = Long.parseLong(t.getValue());
                double score = t.getScore() == null ? 0 : t.getScore();
                best.merge(simItem, score, Math::max);
            }
        }
        List<RecallItem> out = new ArrayList<>(best.size());
        for (var e : best.entrySet()) {
            out.add(new RecallItem(e.getKey(), e.getValue(), RecallChannel.SWING));
        }
        return out;
    }

    /** 种子物品:优先用编排层预取的近期正反馈(取前 n 前缀,与 SQL LIMIT n 逐项等价);未预取则回退查库。 */
    private List<Long> seeds(RecallContext ctx, int n) {
        List<Long> prefetched = ctx.recentPositiveItems();
        if (prefetched != null) {
            return prefetched.size() > n ? prefetched.subList(0, n) : prefetched;
        }
        return recentItems(ctx.userId(), n);
    }

    private List<Long> recentItems(long userId, int n) {
        return recentItemsSource.recentPositiveItems(userId, n);
    }
}
