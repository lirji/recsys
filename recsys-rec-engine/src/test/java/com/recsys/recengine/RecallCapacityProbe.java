package com.recsys.recengine;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendRequest;
import com.recsys.recall.RecallProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.annotation.DirtiesContext;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PG 与 Redis，固定用户流量，覆盖 EmptyRecallSpike 的五分钟观察窗。 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RecallCapacityProbe extends RecommendIntegrationTest {
    @Autowired RecommendOrchestrator orchestrator;
    @Autowired RecallProperties properties;
    @Autowired com.recsys.common.content.ItemCatalogReader catalog;
    @MockBean com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper ads;

    @Autowired com.recsys.recengine.filter.SeenItemsFilter seen;

    @org.junit.jupiter.api.BeforeEach void installFeedback() throws Exception {
        if(engineSettings.getCache().isFeedbackGenerations()
                && Boolean.FALSE.equals(jdbc.queryForObject("SELECT to_regnamespace('feedback_v1') IS NOT NULL",Boolean.class))) {
            jdbc.execute(java.nio.file.Files.readString(java.nio.file.Path.of(
                    "../recsys-behavior/src/main/resources/db/feedback/V001__seen_generation.sql")));
        }
    }

    private String key(long user) {
        if(!engineSettings.getCache().isFeedbackGenerations()) return RedisKeys.recommendResult(user,"feed",3,null);
        var stamp=seen.generation(user).orElseThrow();
        return new RecCache.Scope(user,"feed",3,null).freeze(
                "capacity/generation/cap08/legacy//legacy/no-preferences/"+stamp.keyPart(),java.util.Set.of()).key();
    }

    @Test @Order(1) void capacity() throws Exception {
        // 容器目录在每个用例前才装入。首访前按生产入口预读，单列此开销，不把它混入首访。
        if (Boolean.getBoolean("probe.initialize")) {
            var init = new ColdCatalogInitialization(catalog, properties, true, true);
            long began = System.nanoTime();
            init.afterSingletonsInstantiated();
            long cost = elapsed(began);
            assertEquals("READY", init.health().getDetails().get("catalog"));
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM user_behavior", Long.class));
            assertFalse(redis.hasKey(RedisKeys.seenItems(9000)));
            assertTrue(outcomes().isEmpty() || outcomes().values().stream().allMatch(value -> value == 0));
            System.out.printf("CAPACITY initialized ms=%d%n", cost);
        }
        long start = System.nanoTime();
        System.out.printf("CAPACITY ready=%d processors=%d heap=%d%n", System.currentTimeMillis(),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
        var first = recommend(9000, 3);
        System.out.printf("CAPACITY cold=%d ms=%d%n", first.items().size(), elapsed(start));
        report("cold");
        assertEquals(3, first.items().size());
        assertEquals(3, recommend(9000, 3).items().size());

        // 同一进程，每 500 ms 读一个新的用户，固定场景、候选集和预算，不写曝光或新结果键。
        start = System.nanoTime();
        var durations = new ArrayList<Long>();
        int full = 0, empty = 0;
        var previous = outcomes();
        for (int i = 0; i < 600; i++) {
            Thread.sleep(Math.max(0, 500L * i - elapsed(start)));
            long begin = System.nanoTime();
            var result = orchestrator.naturalCandidates(new RecommendRequest(10000L + i, 3, "feed")).response();
            durations.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - begin));
            var current = outcomes();
            if (result.items().isEmpty()) {
                empty++;
                // 单线程隔离调用按相邻读数求差，避免用全窗聚合猜测某次空结果的原因。
                for (var entry : current.entrySet()) {
                    double delta = entry.getValue() - previous.getOrDefault(entry.getKey(), 0.0);
                    if (delta > 0) System.out.printf("CAPACITY empty index=%d %s delta=%.0f%n", i, entry.getKey(), delta);
                }
            }
            previous = current;
            if (result.items().size() == 3) full++;
        }
        Thread.sleep(Math.max(0, 300_000 - elapsed(start)));
        durations.sort(Long::compare);
        System.out.printf("CAPACITY windowMs=%d full=%d empty=%d p95us=%d p99us=%d%n",
                elapsed(start), full, empty, durations.get(569), durations.get(593));
        report("end");
        assertEquals(600, full);
    }

    /** 单独运行，避免压力断言失败时掩盖合法空集和短列表的结果。 */
    @Test @Order(2) void controls() throws Exception {
        // 只在专属容器内缩小样本。等上一批 HOT 快照自然到期，验证短单和合法空集。
        jdbc.update("DELETE FROM item WHERE item_id > 2");
        Thread.sleep(properties.getCacheBudget().getSnapshotTtlMs() + 100);
        assertEquals(2, recommend(9001, 3).items().size());
        assertFalse(redis.hasKey(key(9001)));
        jdbc.execute("TRUNCATE item RESTART IDENTITY CASCADE");
        Thread.sleep(properties.getCacheBudget().getSnapshotTtlMs() + 100);
        assertTrue(recommend(9002, 3).items().isEmpty());
        assertFalse(redis.hasKey(key(9002)));
        report("controls");
    }

    /** 独占容器内比较新用户、同一热键、每轮失效三种流量。峰值只报告实测值，恢复另作硬断言。 */
    @Test @Order(3) void steps() throws Exception {
        long hot = 9010L;
        String key = key(hot);
        System.out.printf("CAPACITY sharing hot=%s generation=%s%n",properties.getCacheBudget().isShareHot(),
                engineSettings.getCache().isFeedbackGenerations());
        assertEquals(3, recommend(hot,3).items().size());
        assertEquals(Boolean.TRUE, redis.hasKey(key));
        long next = 20000;
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (String mode : java.util.List.of("distinct","hit","invalidate")) {
                for (int concurrency : new int[]{1,4,8,16}) {
                    var before = outcomes();
                    var latencies = new ArrayList<Long>();
                    var exposures = new java.util.HashSet<String>();
                    int full = 0, empty = 0;
                    long start = System.nanoTime();
                    for (int round = 0; round < 10; round++) {
                        if (mode.equals("invalidate")) redis.delete(key);
                        var pending = new ArrayList<java.util.concurrent.Future<Sample>>();
                        var ready = new java.util.concurrent.CountDownLatch(concurrency);
                        var release = new java.util.concurrent.CountDownLatch(1);
                        for (int n = 0; n < concurrency; n++) {
                            long user = mode.equals("distinct") ? next++ : hot;
                            pending.add(executor.submit(() -> {
                                ready.countDown();
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                                var request = new RecommendRequest(user,3,"feed");
                                long began = System.nanoTime();
                                var response = mode.equals("distinct") ? orchestrator.naturalCandidates(request).response()
                                        : orchestrator.recommend(request);
                                return new Sample((System.nanoTime()-began)/1000, response.items());
                            }));
                        }
                        assertTrue(ready.await(5, TimeUnit.SECONDS));
                        release.countDown();
                        for (var pendingSample : pending) {
                            var sample = pendingSample.get(10, TimeUnit.SECONDS);
                            var items = sample.items();
                            latencies.add(sample.micros());
                            if (items.size()==3) full++;
                            if (items.isEmpty()) empty++;
                            assertEquals(items.size(),items.stream().map(i->i.itemId()).distinct().count());
                            if (!mode.equals("distinct")) for (var item : items) {
                                assertNotNull(item.exposureId());
                                assertTrue(exposures.add(item.exposureId()));
                            }
                        }
                    }
                    latencies.sort(Long::compare);
                    int n = latencies.size();
                    System.out.printf("CAPACITY step mode=%s concurrency=%d ms=%d full=%d/%d empty=%d p95us=%d p99us=%d%n",
                            mode,concurrency,elapsed(start),full,n,empty,
                            latencies.get((95*n+99)/100-1),latencies.get((99*n+99)/100-1));
                    outcomes().forEach((metric,count)->{
                        double delta = count-before.getOrDefault(metric,0.0);
                        if (delta>0) System.out.printf("CAPACITY step-delta mode=%s concurrency=%d %s count=%.0f%n",
                                mode,concurrency,metric,delta);
                    });
                    if(mode.equals("hit") || Boolean.getBoolean("probe.requireFull")) assertEquals(n,full);
                }
            }
        }
        Thread.sleep(2000);
        long start = System.nanoTime();
        for (int i=0;i<20;i++) assertEquals(3, orchestrator.naturalCandidates(
                new RecommendRequest(next++,3,"feed")).response().items().size());
        System.out.printf("CAPACITY recovered count=20 ms=%d%n",elapsed(start));
        report("recovered");
    }

    private record Sample(long micros,java.util.List<com.recsys.common.dto.RecommendItem> items) {}

    private java.util.Map<String,Double> outcomes() {
        var values = new java.util.TreeMap<String,Double>();
        for (String name : java.util.List.of("recsys.recall.channel", "recsys.recall.hot", "recsys.recall.execution","recsys.recommend.result.cache.events")) {
            for (Counter counter : metrics.find(name).counters()) {
                values.put(name + counter.getId().getTags(), counter.count());
            }
        }
        return values;
    }

    private long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private void report(String phase) {
        for (var meter : metrics.getMeters()) {
            String name = meter.getId().getName();
            if (!name.startsWith("hikaricp.connections.") && !name.startsWith("recsys.recall.") && !name.startsWith("recsys.executor.")
                    && !name.equals("recsys.recommend.cache") && !name.equals("recsys.recommend.result.cache.events")) continue;
            String value = switch (meter) {
                case Counter c -> "count=" + c.count();
                case Timer t -> "n=" + t.count() + " maxMs=" + t.max(TimeUnit.MILLISECONDS);
                case io.micrometer.core.instrument.Gauge gauge -> "value="+gauge.value();
                case DistributionSummary s -> "n=" + s.count() + " sum=" + s.totalAmount();
                default -> null;
            };
            if (value != null) System.out.printf("CAPACITY %s %s %s %s%n", phase, name, meter.getId().getTags(), value);
        }
    }
}
