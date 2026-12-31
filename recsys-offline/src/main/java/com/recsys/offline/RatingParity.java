package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.common.feature.FeatureService;
import com.recsys.feature.FeatureReadProperties;
import com.recsys.feature.RedisFeatureService;
import com.recsys.offline.DatasetFeaturesJob.Stats;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;
import com.recsys.rank.FeatureAssembler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.*;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 在冻结截点独立重算小批排序输入。期望值不读取基代或新代，在线值只经固定代读取器取得。 */
final class RatingParity {
    record Input(DatasetCheckSource source, FeatureRevisions revisions, int rows) {}
    private record Pair(long user, long item) {}
    record Probe(long user, long item, String category, Map<String,Double> userFields, Map<String,Double> itemFields) {}
    record Report(int samples, Map<String,Integer> missing, Map<String,Integer> values, int deletions) {
        boolean passed() {
            return samples > 0 && missing.isEmpty() && values.isEmpty() && deletions == 0;
        }
    }

    /** 单独统计降级次数。已删除实体本就读空，不能把读超时当成删除验证成功。 */
    static void verify(StringRedisTemplate redis, FeatureRelease release, String digest, int dimensions,
                       Input input) throws InterruptedException {
        var probes = sample(input.source(), input.revisions(), input.rows());
        var meters = new SimpleMeterRegistry();
        try {
            var service = new RedisFeatureService(redis, new FeatureReadProperties(), meters);
            try {
                service.bindRelease(release.id(), "v2");
                long start = System.nanoTime();
                var result = compare(service, probes, dimensions);
                long elapsed = System.nanoTime() - start;
                double failures = meters.find("recsys.feature.read").counters().stream()
                        .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
                LoggerFactory.getLogger(RatingParity.class).info(
                        "固定代排序对照 release={} manifest={} dimensions={} samples={} missing={} values={} deletions={} degraded={} elapsedUs={}",
                        release.id(), digest, dimensions, result.samples(), result.missing(), result.values(),
                        result.deletions(), failures, elapsed / 1000);
                require(result.passed() && failures == 0);
            } finally {
                service.close();
            }
        } finally {
            meters.close();
        }
    }

    /** 每类固定取上限。优先覆盖不同用户、订正和删除，另配交叉候选以覆盖类目回退。 */
    private static List<Probe> sample(DatasetCheckSource source, FeatureRevisions revisions, int expected)
            throws InterruptedException {
        var categories = source.categories();
        var replay = revisions.copy();
        var users = new HashMap<Long,Integer>();
        var items = new HashMap<Long,Integer>();
        var live = new LinkedHashMap<Long,Pair>();
        var changed = new LinkedHashSet<Pair>();
        var removed = new LinkedHashSet<Pair>();
        source.verifiedRatings(r -> {
            var raw = new Sample(r.rowNo(), r.userId(), r.itemId(), r.halfStars() / 2.0,
                    categories.get(r.itemId()), r.eventSeconds());
            var row = revisions.apply(raw);
            if (row == null) {
                if (removed.size() < 8) removed.add(new Pair(raw.userId(), raw.itemId()));
                return;
            }
            users.merge(row.userId(), 1, Integer::sum);
            items.merge(row.itemId(), 1, Integer::sum);
            if (live.size() < 32) live.putIfAbsent(row.userId(), new Pair(row.userId(), row.itemId()));
            if (changed.size() < 8 && raw.rating() != row.rating()) changed.add(new Pair(row.userId(), row.itemId()));
        });
        revisions.verify(expected);
        require(!live.isEmpty());
        var pairs = new LinkedHashSet<>(live.values());
        pairs.addAll(changed);
        pairs.addAll(removed);
        long first = live.values().iterator().next().user();
        for (var pair : live.values()) pairs.add(new Pair(first, pair.item()));
        var userStats = new HashMap<Long,Stats>();
        var itemStats = new HashMap<Long,Stats>();
        for (var p : pairs) {
            if (users.containsKey(p.user())) userStats.put(p.user(), new Stats());
            if (items.containsKey(p.item())) itemStats.put(p.item(), new Stats());
        }
        // 只重算抽样实体，归一化分母仍由全部有效行决定。
        source.verifiedRatings(r -> {
            if (!userStats.containsKey(r.userId()) && !itemStats.containsKey(r.itemId())) return;
            var row = replay.apply(new Sample(r.rowNo(), r.userId(), r.itemId(), r.halfStars() / 2.0,
                    categories.get(r.itemId()), r.eventSeconds()));
            if (row == null) return;
            if (userStats.containsKey(row.userId())) userStats.get(row.userId()).addUser(row);
            if (itemStats.containsKey(row.itemId())) itemStats.get(row.itemId()).add(row.rating());
        });
        int maxUser = Collections.max(users.values()), maxItem = Collections.max(items.values());
        return pairs.stream().map(p -> new Probe(p.user(), p.item(), categories.get(p.item()),
                fields(userStats.get(p.user()), maxUser, false), fields(itemStats.get(p.item()), maxItem, true))).toList();
    }

    private static Map<String,Double> fields(Stats stats, int max, boolean item) {
        if (stats == null) return Map.of();
        var result = new HashMap<String,Double>();
        stats.features(max, item).forEach((key, value) -> result.put(key, Double.parseDouble(value)));
        return result;
    }

    /** 对同一四位舍入协议逐列精确比较。原字段存在性单独核对，合法零值也不能被缺省值替代。 */
    static Report compare(FeatureService service, List<Probe> probes, int dimensions) {
        require(!probes.isEmpty() && (dimensions == 5 || dimensions == 8));
        var order = dimensions == 5 ? FeatureSchema.BASIC : FeatureSchema.EXTENDED;
        var ids = probes.stream().map(Probe::item).distinct().toList();
        var items = service.itemFeatures(ids);
        var users = new HashMap<Long,Map<String,Double>>();
        var missing = new TreeMap<String,Integer>();
        var values = new TreeMap<String,Integer>();
        int deletions = 0;
        for (var p : probes) {
            var user = users.computeIfAbsent(p.user(), service::userFeatures);
            var item = items.getOrDefault(p.item(), Map.of());
            if (p.userFields().isEmpty() && !user.isEmpty()) deletions++;
            if (p.itemFields().isEmpty() && !item.isEmpty()) deletions++;
            var offline = FeatureAssembler.assemble(p.userFields(), p.itemFields(), p.category(), order);
            var online = FeatureAssembler.assemble(user, item, p.category(), order);
            var keys = List.of("item_pop_norm", "item_avg_rating", "user_act_norm", "user_avg_rating",
                    "catavg:" + p.category(), "catcnt_norm:" + p.category(), "catratio:" + p.category(), "item_rating_std");
            for (int i = 0; i < order.size(); i++) {
                boolean fromItem = i < 2 || i == 7;
                var expected = fromItem ? p.itemFields() : p.userFields();
                var actual = fromItem ? item : user;
                if (expected.containsKey(keys.get(i)) != actual.containsKey(keys.get(i)))
                    missing.merge(order.get(i), 1, Integer::sum);
                if (!Double.isFinite(online[i]) || online[i] != offline[i])
                    values.merge(order.get(i), 1, Integer::sum);
            }
        }
        return new Report(probes.size(), missing, values, deletions);
    }
}
