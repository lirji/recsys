package com.recsys.recengine.filter.seen;

import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.common.constant.ActionType;
import com.recsys.platform.behavior.LegacyBehaviorCodec;
import com.recsys.recengine.filter.SeenRedis;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.recsys.recengine.filter.seen.SeenRecoveryFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 独占单分区和消费组，唯一生产者是网关下游的行为服务。 */
public final class GatewayLiveProbe implements AutoCloseable {
    private final KafkaFixture broker = new KafkaFixture();
    private final String group = group();
    private final String topic = LegacyBehaviorAccepted.LIVE_TOPIC + ".gateway-" + UUID.randomUUID();
    private final SeenRecoveryFixture fixture;
    private SeenRecoveryFixture.Runtime live;
    private String receivedId;

    /** 在首个 HTTP 请求前登记保留起点，并核对空流位点。 */
    public GatewayLiveProbe(PostgreSQLContainer<?> pg, GenericContainer<?> cache, boolean delayed) throws Exception {
        fixture = new SeenRecoveryFixture(pg);
        try {
            broker.start();
            SeenRecoveryFixture.topic(bootstrap(), topic, 1);
            // 新 broker 建立内部位点主题期间，管理客户端可能先耗尽重试。只重查组状态，不重复登记起点。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            try (var client = admin(bootstrap())) {
                while (true) {
                    try {
                        var prior = client.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                                .get(6, TimeUnit.SECONDS);
                        assertTrue(prior.isEmpty(), "独占消费组已有提交位点");
                        break;
                    } catch (java.util.concurrent.ExecutionException failure) {
                        if (failure.getCause() instanceof org.apache.kafka.common.errors.GroupIdNotFoundException) break;
                        if (!(failure.getCause() instanceof org.apache.kafka.common.errors.RetriableException)
                                || System.nanoTime() >= deadline) throw failure;
                        Thread.sleep(300);
                    }
                }
            }
            live = fixture.runtime(SeenStream.LIVE, bootstrap(), topic, group, cache.getHost(), cache.getMappedPort(6379));
            live.projection.enableGenerations(true);
            live.initialize();
            assertEquals(0L, offset(bootstrap(), group, topic, 0));
            if (!delayed) live.listener.start();
        } catch (Exception | AssertionError failure) {
            close();
            throw failure;
        }
    }

    /** 仅向隔离行为服务提供本轮 broker。 */
    public String bootstrap() { return broker.bootstrap(); }
    /** 避免复用共享主题。 */
    public String liveTopic() { return topic; }

    /** 消费提交后核对真实消息、处理结果及用户集合，完成前不允许刷新。 */
    public void confirm(long user, long item, String exposure, long history) throws Exception {
        await(() -> Long.valueOf(1).equals(offset(bootstrap(), group, topic, 0)), 30);
        var record = fixture.at(SeenStream.LIVE, 0, 0);
        assertEquals("APPLIED", record.status());
        assertEquals(topic, record.topic());
        assertEquals(group, record.groupId());
        var event = new LegacyBehaviorCodec().decode(new String(record.keyBytes(), UTF_8),
                new String(record.valueBytes(), UTF_8));
        receivedId = event.eventId();
        assertEquals(LegacyBehaviorAccepted.Origin.BEHAVIOR_POST, event.origin());
        assertEquals(ActionType.CLICK, event.behavior().action());
        assertEquals(Long.toString(user), event.behavior().userId());
        assertEquals(Long.toString(item), event.behavior().itemId());
        assertEquals(exposure, event.behavior().exposureId());
        var generation = SeenRedis.generation(live.redis, user).orElseThrow();
        assertEquals(1L, generation.generation());
        assertEquals(history + 1, generation.members());
        assertTrue(SeenRedis.intersects(live.redis, user, java.util.List.of(item)).orElseThrow());
    }

    /** 先验证消息已发布且本组还未读取，排除把发件箱等待误当成 Kafka 积压。 */
    public void verifyBacklog() throws Exception {
        assertFalse(live.listener.isRunning());
        verifyOffsets(0L);
        assertNull(fixture.at(SeenStream.LIVE, 0, 0));
    }

    /** 两次观察完成后才启动真实消费者，不直接写反馈代或修改位点。 */
    public void startConsumer() {
        assertFalse(live.listener.isRunning());
        live.listener.start();
    }

    /** 同号 HTTP 重试后核对发件箱事件身份、消费位点和分区末端。 */
    public void verifyRetry(String eventId) throws Exception {
        assertEquals(eventId, receivedId);
        verifyOffsets(1L);
    }

    private void verifyOffsets(long expected) throws Exception {
        var partition = new org.apache.kafka.common.TopicPartition(topic, 0);
        try (var client = admin(bootstrap())) {
            var end = client.listOffsets(java.util.Map.of(partition,
                    org.apache.kafka.clients.admin.OffsetSpec.latest())).partitionResult(partition);
            assertEquals(1L, end.get(5, TimeUnit.SECONDS).offset());
            assertEquals(expected, offset(bootstrap(), group, topic, 0));
        }
    }

    @Override public void close() {
        try {
            if (live != null) live.close();
        } finally {
            closeObserver();
            broker.stop();
        }
    }
}
