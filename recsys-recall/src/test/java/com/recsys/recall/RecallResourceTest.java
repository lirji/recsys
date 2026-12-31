package com.recsys.recall;

import com.recsys.common.recall.*;
import com.recsys.recall.channel.*;
import com.recsys.recall.execution.RecallExecution;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import static org.junit.jupiter.api.Assertions.*;

/** 以不响应中断的慢调用验证真实资源占用，不能仅断言Future已cancel。 */
@Tag("recall-resilience")
class RecallResourceTest {
    RecallProperties properties;
    SimpleMeterRegistry meters;
    RecallExecution execution;
    CountDownLatch release;
    private final CountDownLatch slowEntered = new CountDownLatch(2);
    private final CountDownLatch hotReturned = new CountDownLatch(1);
    // 无外部 IO 的受控替身，误触发读源时显式失败，避免限时用例启动动态代理。
    private static final RecentPositiveItemsSource UNUSED_SEEDS = new RecentPositiveItemsSource(null) {
        @Override public List<Long> recentPositiveItems(long userId, int limit) {
            throw new AssertionError("不应触发种子预取");
        }
    };
    private static final BehaviorSequenceSource UNUSED_SEQUENCE = new BehaviorSequenceSource(null, null) {
        @Override public List<Long> sequence(long userId, int limit, BooleanSupplier expired) {
            throw new AssertionError("不应触发序列预取");
        }
    };

    @BeforeEach void setup() throws Exception {
        properties = new RecallProperties(); var p = properties.getParallel();
        p.setPoolSize(2); p.setQueueCapacity(1); p.setFastPoolSize(1); p.setFastQueueCapacity(1);
        p.setPrefetchPoolSize(1); p.setPrefetchQueueCapacity(1); p.setMaxRequests(4);
        p.setTimeoutMs(80); p.setTotalTimeoutMs(80); p.setPrefetchTimeoutMs(20);
        meters = new SimpleMeterRegistry(); execution = new RecallExecution(properties, meters); release = new CountDownLatch(1);
        ready(execution.fast);
        ready(execution.prefetch);
    }

    /** 仅验证线程、上下文初始化，业务和限时仍由测试中的真实请求执行。 */
    private void ready(ThreadPoolExecutor pool) throws Exception {
        try (var request = execution.admit(0)) {
            var check = execution.submit(pool, request, System.nanoTime() + TimeUnit.SECONDS.toNanos(1), () -> true);
            assertTrue(check.get(1, TimeUnit.SECONDS));
        }
        await(() -> execution.activeRequests() == 0);
    }
    @AfterEach void close() { release.countDown(); execution.close(); meters.close(); }
    ChannelRecaller channel(RecallChannel name, Function<RecallContext, List<RecallItem>> call) {
        return new ChannelRecaller() {
            public RecallChannel channel() { return name; }
            public List<RecallItem> recall(RecallContext ctx) { return call.apply(ctx); }
        };
    }
    List<RecallItem> slow(RecallContext ctx) {
        slowEntered.countDown();
        boolean interrupted = false;
        // 模拟不响应取消的调用；看门狗只防止测试自身失去放行路径，不能替代产品超时。
        long guard = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (release.getCount() > 0) {
            try {
                assertTrue(release.await(guard - System.nanoTime(), TimeUnit.NANOSECONDS), "慢路未放行");
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return List.of(new RecallItem(99, 1, RecallChannel.VECTOR));
    }
    MultiChannelRecallService service(List<ChannelRecaller> channels, RecentPositiveItemsSource seeds) {
        return new MultiChannelRecallService(channels, properties, seeds, UNUSED_SEQUENCE, execution);
    }
    @Test void oneDeadlinePreservesReadyHotAndHotUserCannotRefillCancelledButRunningSlots() throws Exception {
        var slowCalls = new AtomicInteger();
        var service = service(List.of(channel(RecallChannel.VECTOR, ctx -> { slowCalls.incrementAndGet(); return slow(ctx); }),
                channel(RecallChannel.SEMANTIC, this::slow), channel(RecallChannel.GRAPH, this::slow),
                channel(RecallChannel.HOT, ctx -> {
                    var items = List.of(new RecallItem(7, 2, RecallChannel.HOT));
                    hotReturned.countDown();
                    return items;
                })), UNUSED_SEEDS);
        try {
            long begin = System.nanoTime(); var result = service.recall(new RecallContext(1, 10, "load"));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) < 250, "等待不能按3条慢路逐项累加");
            assertEquals(0, slowEntered.getCount(), "两条慢路都应进入业务");
            assertEquals(0, hotReturned.getCount(), "快路应在截止前产生结果");
            assertEquals(List.of(7L), result.stream().map(RecallItem::itemId).toList());
            assertEquals(1, execution.activeRequests()); assertEquals(2, execution.slow.getActiveCount());
            assertEquals(0, execution.slow.getQueue().size(), "被取消的队列任务应真实移除");
            for (int i = 0; i < 100; i++) assertTrue(service.recall(new RecallContext(1, 10, "load")).isEmpty());
            assertEquals(1, slowCalls.get());
            assertEquals(100, meters.get("recsys.recall.requests").tag("outcome", "rejected").counter().count());
            assertEquals(100, meters.get("recsys.recall.execution").tag("outcome", "user_rejected").counter().count());
            assertEquals(4, meters.get("recsys.recall.channel").counters().stream().mapToDouble(c -> c.count()).sum());
            var latencies = new ArrayList<Long>();
            for (int i = 2; i < 202; i++) {
                long started = System.nanoTime();
                var normal = service.recall(new RecallContext(i, 10, "normal", List.of(RecallChannel.HOT), Map.of()));
                assertFalse(normal.isEmpty(), this::diagnostics);
                assertEquals(7L, normal.getFirst().itemId());
                latencies.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - started));
            }
            latencies.sort(Long::compare);
            assertTrue(latencies.get(197) < 200_000);
            assertEquals(100, meters.counter("recsys.recall.execution", "outcome", "user_rejected").count());
            org.slf4j.LoggerFactory.getLogger(getClass()).info("C20 mixed-load normal=200 hotspotRejected=100 p95us={} p99us={} slowActive={} queue={}",
                    latencies.get(189), latencies.get(197), execution.slow.getActiveCount(), execution.slow.getQueue().size());
        } finally {
            release.countDown();
        }
        await(() -> execution.activeRequests() == 0);
        assertFalse(service.recall(new RecallContext(1, 10, "normal", List.of(RecallChannel.HOT), Map.of())).isEmpty());
    }
    /** 两份历史共用截止时间，任一源卡住都不能丢弃另一份及时完成的数据。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void independentPrefetchKeepsReadyHistory(boolean slowSeed) throws Exception {
        execution.prefetch.setMaximumPoolSize(2);
        execution.prefetch.setCorePoolSize(2);
        properties.getParallel().setPrefetchTimeoutMs(300);
        properties.getParallel().setTotalTimeoutMs(1500);
        properties.getParallel().setTimeoutMs(800);
        var seeds = new RecentPositiveItemsSource(null) {
            @Override public List<Long> recentPositiveItems(long user, int limit) {
                if (slowSeed) slow(null);
                return List.of(41L);
            }
        };
        var sequence = new BehaviorSequenceSource(null, null) {
            @Override public List<Long> sequence(long user, int limit, BooleanSupplier expired) {
                if (!slowSeed) slow(null);
                return List.of(42L);
            }
        };
        var seen = new AtomicReference<RecallContext>();
        var channels = List.of(channel(RecallChannel.I2I, ctx -> List.of()),
                channel(RecallChannel.MULTI_INTEREST, ctx -> { seen.set(ctx); return List.of(); }));
        var service = new MultiChannelRecallService(channels, properties, seeds, sequence, execution);
        try {
            service.recall(new RecallContext(1, 10, "feed"));
            assertNotNull(seen.get());
            assertEquals(slowSeed ? List.of() : List.of(41L), seen.get().recentPositiveItems());
            assertEquals(slowSeed ? List.of(42L) : List.of(), seen.get().behaviorSequence());
            assertEquals(1, execution.activeRequests());
        } finally {
            release.countDown();
        }
        await(() -> execution.activeRequests() == 0);
    }

    /** 预取池无空位时，仍保留上游已经提供的信息，不改成空结果。 */
    @Test void queueRejectionPreservesSuppliedHistory() throws Exception {
        var seen = new AtomicReference<RecallContext>();
        var service = service(List.of(channel(RecallChannel.I2I, ctx -> { seen.set(ctx); return List.of(); }),
                channel(RecallChannel.MULTI_INTEREST, ctx -> List.of())), UNUSED_SEEDS);
        try (var request = execution.admit(2)) {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            execution.submit(execution.prefetch, request, deadline, () -> slow(null));
            await(() -> execution.prefetch.getActiveCount() == 1);
            execution.submit(execution.prefetch, request, deadline, () -> true);
            service.recall(new RecallContext(1, 10, "feed").withBehaviorSequence(List.of(9L)));
            assertEquals(List.of(9L), seen.get().behaviorSequence());
            assertEquals(List.of(), seen.get().recentPositiveItems());
        } finally {
            release.countDown();
        }
    }

    @Test void prefetchTimeoutSuppliesEmptySeedAndDoesNotTriggerChannelDatabaseFanout() {
        // 20 ms 内直接记录业务入口，避免把 Mockito 首次代理分派算作数据源执行。
        var calls = new AtomicInteger();
        var source = new RecentPositiveItemsSource(null) {
            @Override public List<Long> recentPositiveItems(long userId, int limit) {
                calls.incrementAndGet();
                slow(null);
                return List.of(42L);
            }
        };
        var service = service(List.of(channel(RecallChannel.I2I, ctx -> {
            assertEquals(List.of(), ctx.recentPositiveItems()); return List.of(new RecallItem(8, 1, RecallChannel.I2I));
        })), source);
        assertEquals(8L, service.recall(new RecallContext(1, 10, "test")).getFirst().itemId());
        assertEquals(1, calls.get(), this::diagnostics);
        assertEquals(1, execution.activeRequests());
    }
    @Test void serialModeStillHasOneDeadlineAndInterruptIsPreserved() throws Exception {
        properties.getParallel().setEnabled(false);
        var service = service(List.of(channel(RecallChannel.VECTOR, this::slow), channel(RecallChannel.HOT, ctx -> List.of())), UNUSED_SEEDS);
        long begin = System.nanoTime(); assertTrue(service.recall(new RecallContext(1, 10, "test")).isEmpty());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) < 250);
        AtomicBoolean interrupted = new AtomicBoolean();
        var worker = new Thread(() -> { Thread.currentThread().interrupt(); service.recall(new RecallContext(2, 10, "test")); interrupted.set(Thread.currentThread().isInterrupted()); });
        worker.start(); worker.join(1000); assertFalse(worker.isAlive()); assertTrue(interrupted.get());
    }
    @Test void fullAdmissionAndQueueRejectExplicitlyThenRecover() throws Exception {
        var requests = new ArrayList<RecallExecution.Request>();
        for (int i = 0; i < 4; i++) { var request = execution.admit(i); assertNotNull(request); requests.add(request); }
        assertNull(execution.admit(10));
        // activeCount包含beforeExecute；只有业务实际进入后，取消才应保留在途槽。
        var entered = new CountDownLatch(1);
        var first = execution.submit(execution.fast, requests.getFirst(), System.nanoTime() + TimeUnit.SECONDS.toNanos(10), () -> { entered.countDown(); return slow(null); });
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        var queued = execution.submit(execution.fast, requests.get(1), System.nanoTime() + TimeUnit.SECONDS.toNanos(10), List::of);
        assertNull(execution.submit(execution.fast, requests.get(2), System.nanoTime() + TimeUnit.SECONDS.toNanos(10), List::of));
        queued.cancel(true); assertEquals(0, execution.fast.getQueue().size());
        first.cancel(true); requests.forEach(RecallExecution.Request::close); assertEquals(1, execution.activeRequests());
        release.countDown(); await(() -> execution.activeRequests() == 0);
    }
    @Test void completedChannelsRetainNormalizationRrfAndSourcePriority() throws Exception {
        // 本例验证成功融合；饱和拒绝由独立用例验证，给两条成功通道足够队列容量。
        execution.close(); properties.getParallel().setFastQueueCapacity(2);
        execution = new RecallExecution(properties, meters);
        var service = service(List.of(
                channel(RecallChannel.HOT, ctx -> List.of(new RecallItem(7, 100, RecallChannel.HOT), new RecallItem(8, 50, RecallChannel.HOT))),
                channel(RecallChannel.TAG, ctx -> List.of(new RecallItem(8, 4, RecallChannel.TAG)))), UNUSED_SEEDS);
        // 本例验证已就绪快池；空任务只完成线程和上下文初始化，不预先执行召回或融合。
        ready(execution.fast);
        var normal = service.recall(new RecallContext(11, 10, "normal"));
        assertEquals(List.of(7L, 8L), normal.stream().map(RecallItem::itemId).toList(), this::diagnostics);
        assertEquals(1, normal.get(0).recallScore()); assertEquals(1, normal.get(1).recallScore());
        assertEquals(RecallChannel.TAG, normal.get(1).channel());
        assertEquals(List.of(RecallChannel.TAG, RecallChannel.HOT), normal.get(1).channels());
        var rrf = service.recall(new RecallContext(12, 10, "search", List.of(), Map.of("recall-fusion", "rrf")));
        assertTrue(rrf.get(0).recallScore() < rrf.get(1).recallScore()); assertEquals(1, rrf.get(1).recallScore());
    }

    /** 双路异常不能伪装成空目录；合法空集、其他路有结果和未开启策略仍按原约定。 */
    @Test void feedRejectsOnlyWhenBothFallbacksFail() throws Exception {
        // 仅本例一次提交三路，使用独立三槽队列；过载实验仍使用原单槽夹具。
        execution.close();
        properties.getParallel().setFastQueueCapacity(3);
        execution = new RecallExecution(properties, meters);
        ready(execution.fast);
        var unavailable=service(List.of(channel(RecallChannel.HOT,c->null),channel(RecallChannel.COLD,c->null),
                channel(RecallChannel.TAG,c->List.of())),UNUSED_SEEDS);
        assertTrue(unavailable.recall(new RecallContext(901,3,"feed")).isEmpty());
        properties.getCacheBudget().setRejectUnavailableFeed(true);
        await(()->execution.activeRequests()==0);
        var error=assertThrows(com.recsys.common.error.PublicErrorException.class,
                ()->unavailable.recall(new RecallContext(902,3,"feed")));
        assertEquals(503,error.errorCode().httpStatus());
        await(()->execution.activeRequests()==0);
        assertTrue(unavailable.recall(new RecallContext(903,3,"search")).isEmpty());
        await(()->execution.activeRequests()==0);
        var empty=service(List.of(channel(RecallChannel.HOT,c->List.of()),channel(RecallChannel.COLD,c->null)),UNUSED_SEEDS);
        assertTrue(empty.recall(new RecallContext(904,3,"feed")).isEmpty());
        await(()->execution.activeRequests()==0);
        var other=service(List.of(channel(RecallChannel.HOT,c->null),channel(RecallChannel.COLD,c->null),
                channel(RecallChannel.TAG,c->List.of(new RecallItem(7L,1,RecallChannel.TAG)))),UNUSED_SEEDS);
        assertEquals(7L,other.recall(new RecallContext(905,3,"feed")).getFirst().itemId());
    }

    @Test void distinguishNoRouteFailureNullAndReturnedEmpty() throws Exception {
        var service = service(List.of(
                channel(RecallChannel.HOT, ctx -> List.of()),
                channel(RecallChannel.TAG, ctx -> { throw new IllegalStateException(); }),
                channel(RecallChannel.VECTOR, ctx -> null)), UNUSED_SEEDS);
        for (var name : List.of(RecallChannel.GRAPH, RecallChannel.HOT, RecallChannel.TAG, RecallChannel.VECTOR)) {
            assertTrue(service.recall(new RecallContext(42, 3, "feed", List.of(name), Map.of())).isEmpty());
            // Future.get 可早于 Task.run 的 finally 返回。同用户下一例必须等前一例真正释放配额，
            // 否则测到的是 user_rejected，无法验证失败、空值和空集合的独立分类。
            await(() -> execution.activeRequests() == 0);
        }
        assertEquals(1, meters.get("recsys.recall.requests").tag("outcome", "no_channel").counter().count());
        assertEquals(1, meters.get("recsys.recall.requests").tag("outcome", "returned_empty").counter().count());
        assertEquals(2, meters.get("recsys.recall.requests").tag("outcome", "no_success").counter().count());
        assertEquals(1, meters.get("recsys.recall.channel").tags("channel", "TAG", "outcome", "failed").counter().count());
        assertEquals(1, meters.get("recsys.recall.channel").tags("channel", "VECTOR", "outcome", "unknown").counter().count());
        var size = meters.get("recsys.recall.candidates").summary();
        assertEquals(1, size.count());
        assertEquals(0, size.totalAmount());
    }

    /** 失败时随 XML 留下各池排队峰值和渠道结果，不在限时的业务线程输出。 */
    private String diagnostics() {
        var evidence = new StringBuilder("召回诊断");
        for (var meter : meters.getMeters()) {
            if (meter instanceof io.micrometer.core.instrument.Counter counter) {
                evidence.append(" ").append(meter.getId()).append("=").append(counter.count());
            } else if (meter instanceof io.micrometer.core.instrument.Timer timer) {
                evidence.append(" ").append(meter.getId()).append(" maxMs=").append(timer.max(TimeUnit.MILLISECONDS));
            }
        }
        return evidence.toString();
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean()) { assertTrue(System.nanoTime() < end); Thread.sleep(5); }
    }
}
