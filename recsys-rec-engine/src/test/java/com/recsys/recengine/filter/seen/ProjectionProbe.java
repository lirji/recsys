package com.recsys.recengine.filter.seen;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static com.recsys.recengine.filter.seen.SeenRecoveryFixture.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 在测试容器独占的 PG schema 中核对已看投影，Redis 与被测引擎共用。 */
public final class ProjectionProbe implements AutoCloseable {
    private final KafkaFixture kafka = new KafkaFixture();
    private final String topic = topic();
    private final String group = group();
    private SeenRecoveryFixture fixture;
    private SeenRecoveryFixture.Runtime runtime;
    private long expected;

    /** 首次请求前建好独立组，不用推荐请求预热。 */
    public void start(PostgreSQLContainer<?> pg, GenericContainer<?> redis) throws Exception {
        kafka.start();
        fixture = new SeenRecoveryFixture(pg);
        topic(kafka.bootstrap(), topic, 1);
        awaitCoordinator(kafka.bootstrap(), group);
        runtime = fixture.runtime(kafka.bootstrap(), topic, group, redis.getHost(), redis.getMappedPort(6379));
        runtime.initialize();
        runtime.listener.start();
    }

    /** 把 Kafka 应答与投影可见分开记录，不能用消费位点代替业务可见。 */
    public long publish(long user, long item, String action) throws Exception {
        String json = "{\"userId\":" + user + ",\"itemId\":" + item + ",\"action\":\"" + action + "\"}";
        long accepted = send(kafka.bootstrap(), topic, 0, null, json.getBytes(StandardCharsets.UTF_8));
        expected++;
        return accepted;
    }

    /** 逐条断言最终状态和下一消费位点。 */
    public void verify(boolean positive) throws Exception {
        await(() -> Objects.equals(expected, offset(kafka.bootstrap(), group, topic, 0)), 30);
        String status = fixture.at(0, expected - 1).status();
        assertEquals(positive ? "APPLIED" : "NO_EFFECT", status);
        System.out.printf("WINDOW offset=%d status=%s%n", expected, status);
    }

    /** 退出本次独立消费组并释放测试容器。 */
    @Override public void close() {
        try {
            if (runtime != null) runtime.close();
        } finally {
            closeObserver();
            kafka.close();
        }
    }
}
