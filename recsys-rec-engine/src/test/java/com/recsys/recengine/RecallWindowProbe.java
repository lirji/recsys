package com.recsys.recengine;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendRequest;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallItem;
import com.recsys.common.recall.RecallService;
import com.recsys.recengine.filter.SeenItemsFilter;
import com.recsys.recengine.filter.seen.ProjectionProbe;
import com.recsys.recall.RecallProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 手动专项。每个读源单独启动 JVM 和真实容器，不加入普通单测的时长。 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(RecallWindowProbe.FixedCandidates.class)
class RecallWindowProbe extends RecommendIntegrationTest {
    /** 仅用于新鲜度对照，不改变默认真实召回路径。固定 12 项与父类入库种子一一对应。 */
    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "probe.fixed", havingValue = "true")
    static class FixedCandidates {
        @Bean @Primary RecallService sampleRecall() {
            var candidates = java.util.stream.LongStream.rangeClosed(1, 12)
                    .mapToObj(id -> new RecallItem(id, (13.0 - id) / 12, RecallChannel.HOT)).toList();
            return request -> candidates;
        }
    }

    @Autowired RecallService input;
    @Autowired SeenItemsFilter seen;
    @Autowired RecallProperties recall;
    @Autowired RecommendOrchestrator orchestrator;
    @Value("${recsys.behavior.seen-source}") String source;
    @Value("${recsys.cache.rec-ttl-seconds}") int ttl;
    // 排除广告定时刷新对外部 ShardingSphere 数据库的访问。
    @MockBean com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper ads;
    private record Sample(long uid, String scenario, long target, String key, long expiry) {}

    @Test void window() throws Exception {
        boolean fixed = Boolean.getBoolean("probe.fixed");
        assertEquals(!fixed, input instanceof com.recsys.recall.MultiChannelRecallService);
        assertFalse(fixed && Boolean.getBoolean("probe.initialize"), "固定候选不用于预热实验");
        System.out.printf("WINDOW input=%s%n", fixed ? "fixed" : "real");
        var budget = recall.getParallel();
        System.out.printf("WINDOW ready=%d source=%s ttl=%d total=%d channel=%d prefetch=%d%n",
                System.currentTimeMillis(), source, ttl, budget.getTotalTimeoutMs(), budget.getTimeoutMs(), budget.getPrefetchTimeoutMs());
        assertTrue(List.of("db", "replica").contains(source));
        try (var projection = source.equals("replica") ? new ProjectionProbe() : null) {
            if (projection != null) projection.start(POSTGRES, REDIS);
            // 默认测进程冷启动；显式对照组单独使用一个用户，既不签发曝光也不写结果键。
            if (Boolean.getBoolean("probe.initialize")) {
                long start = System.currentTimeMillis();
                var worker = Executors.newSingleThreadExecutor();
                try {
                    var warm = worker.submit(() -> orchestrator.naturalCandidates(
                            new RecommendRequest(4999, 3, "feed")).response());
                    var response = warm.get(5, TimeUnit.SECONDS);
                    System.out.printf("WINDOW initializationMs=%d items=%d%n",
                            System.currentTimeMillis() - start, response.items().size());
                    assertTrue(response.items().stream().allMatch(item -> item.exposureId() == null));
                    assertFalse(redis.hasKey(RedisKeys.recommendResult(4999, "feed", 3, null)));
                } finally {
                    worker.shutdownNow();
                }
                counters("initialize");
            }
            var samples = new ArrayList<Sample>();
            long uid = 5000;
            for (String scenario : List.of("click", "duplicate", "impression", "all")) {
                uid++;
                String key = RedisKeys.recommendResult(uid, "feed", 3, null);
                assertFalse(redis.hasKey(key));
                long target = read(uid, "cold-" + scenario, false).getFirst();
                long remaining = redis.getExpire(key, TimeUnit.MILLISECONDS);
                assertTrue(remaining > 0);
                var sample = new Sample(uid, scenario, target, key, System.currentTimeMillis() + remaining);
                assertTrue(seen.seenItems(uid).isEmpty());
                sample(sample, "before", true);
                String action = scenario.equals("impression") ? "IMPRESSION" : "CLICK";
                int count = scenario.equals("all") ? 12 : scenario.equals("duplicate") ? 2 : 1;
                for (int i = 1; i <= count; i++) {
                    long item = count == 12 ? i : target;
                    long accepted;
                    if (projection != null) {
                        accepted = projection.publish(uid, item, action);
                    } else {
                        jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (?,?,?,1)", uid, item, action);
                        accepted = System.currentTimeMillis();
                    }
                    boolean positive = action.equals("CLICK");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (positive && !seen.seenItems(uid).contains(item)) {
                        assertTrue(System.nanoTime() < deadline);
                        Thread.sleep(10);
                    }
                    long observed = System.currentTimeMillis();
                    if (projection != null) projection.verify(positive);
                    assertEquals(positive, seen.seenItems(uid).contains(item));
                    System.out.printf("WINDOW case=%s action=%s accepted=%d visible=%d%n",
                            scenario, action, accepted, positive ? observed : -1);
                }
                sample(sample, "effective", scenario.equals("impression"));
                // 首次重算会重新设置键的真实有效期，后续测量按新键时间安排。
                remaining=redis.getExpire(key,TimeUnit.MILLISECONDS);
                assertTrue(remaining>0);
                samples.add(new Sample(uid,scenario,target,key,System.currentTimeMillis()+remaining));
            }
            samples.sort(java.util.Comparator.comparingLong(Sample::expiry));
            for (var s : samples) waitAndRead(s, "middle", -ttl * 500L);
            for (var s : samples) if (!s.scenario.equals("all")) waitAndRead(s,"near",-5000);
            // 全看完时每页都会重新过滤并走兼容兜底，最后单独等它的临期重写自然过期。
            for (var s : samples) if (!s.scenario.equals("all")) waitAndRead(s,"expired",150);
            for (var s : samples) if (s.scenario.equals("all")) {
                long left=redis.getExpire(s.key,TimeUnit.MILLISECONDS);
                Thread.sleep(Math.max(0,left-5000));
                sample(s,"near",false);
                left=redis.getExpire(s.key,TimeUnit.MILLISECONDS);
                Thread.sleep(Math.max(0,left+150));
                sample(s,"expired",false);
            }
            assertTrue(metrics.get("recsys.recommend.seen_cleared").counter().count() > 0);
        }
    }

    private void waitAndRead(Sample sample, String phase, long offset) throws Exception {
        Thread.sleep(Math.max(0, sample.expiry + offset - System.currentTimeMillis()));
        sample(sample,phase,offset<0 && !sample.scenario.equals("all"));
    }

    private void sample(Sample sample, String phase, boolean hit) throws Exception {
        long remaining = redis.getExpire(sample.key, TimeUnit.MILLISECONDS);
        if(phase.equals("expired")) assertEquals(-2,remaining);
        if(phase.equals("near")) assertTrue(remaining>0 && remaining<6000);
        boolean repeated = read(sample.uid, phase + "-" + sample.scenario, hit).contains(sample.target);
        System.out.printf("WINDOW phase=%s case=%s remaining=%d repeat=%s%n", phase, sample.scenario, remaining, repeated);
        assertEquals(phase.equals("before") || sample.scenario.equals("impression") || sample.scenario.equals("all"), repeated);
    }

    private void counters(String phase) {
        for (var meter : metrics.getMeters()) {
            if (meter.getId().getName().startsWith("recsys.recall.") && meter instanceof io.micrometer.core.instrument.Counter c) {
                System.out.printf("WINDOW %s %s count=%.0f%n", phase, c.getId(), c.count());
            }
        }
    }

    private List<Long> read(long uid, String phase, boolean hit) throws Exception {
        var meter = metrics.counter("recsys.recommend.cache", "result", hit ? "hit" : "miss");
        double previous = meter.count();
        long started = System.currentTimeMillis();
        var ids = recommend(uid, 3).items().stream().map(RecommendItem::itemId).toList();
        System.out.printf("WINDOW phase=%s start=%d ms=%d count=%d expectedCache=%s delta=%.0f%n",
                phase, started, System.currentTimeMillis() - started, ids.size(), hit ? "hit" : "miss", meter.count() - previous);
        if (phase.equals("cold-click") || ids.isEmpty()) counters(phase);
        assertEquals(previous + 1, meter.count());
        assertEquals(3, ids.size());
        return ids;
    }
}
