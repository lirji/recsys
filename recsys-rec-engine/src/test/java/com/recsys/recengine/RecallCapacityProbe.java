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
    @MockBean com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper ads;

    @Test @Order(1) void capacity() throws Exception {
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
        assertFalse(redis.hasKey(RedisKeys.recommendResult(9001, "feed", 3, null)));
        jdbc.execute("TRUNCATE item RESTART IDENTITY CASCADE");
        Thread.sleep(properties.getCacheBudget().getSnapshotTtlMs() + 100);
        assertTrue(recommend(9002, 3).items().isEmpty());
        assertFalse(redis.hasKey(RedisKeys.recommendResult(9002, "feed", 3, null)));
        report("controls");
    }

    private java.util.Map<String,Double> outcomes() {
        var values = new java.util.TreeMap<String,Double>();
        for (String name : java.util.List.of("recsys.recall.channel", "recsys.recall.hot", "recsys.recall.execution")) {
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
            if (!name.startsWith("recsys.recall.") && !name.startsWith("recsys.executor.")
                    && !name.equals("recsys.recommend.cache") && !name.equals("recsys.recommend.result.cache.events")) continue;
            String value = switch (meter) {
                case Counter c -> "count=" + c.count();
                case Timer t -> "n=" + t.count() + " maxMs=" + t.max(TimeUnit.MILLISECONDS);
                case DistributionSummary s -> "n=" + s.count() + " sum=" + s.totalAmount();
                default -> null;
            };
            if (value != null) System.out.printf("CAPACITY %s %s %s %s%n", phase, name, meter.getId().getTags(), value);
        }
    }
}
