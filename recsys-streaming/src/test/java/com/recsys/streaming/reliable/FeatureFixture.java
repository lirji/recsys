package com.recsys.streaming.reliable;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.common.behavior.LegacyBehaviorAccepted.*;
import com.recsys.common.constant.ActionType;
import com.recsys.platform.behavior.LegacyBehaviorCodec;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.apache.flink.configuration.CheckpointingOptions;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.execution.JobClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** 每个测试拥有独立topic/namespace/checkpoint；绝不使用共享开发数据。 */
final class FeatureFixture {
    static final String SOURCE = "7948deba-fce8-493b-9626-b56c7333fc30";
    static byte[] event(long id, long item, long ts, ActionType action) {
        return event(id,1,item,ts,action);
    }

    /** 分区交错测试保留真实用户键，不用单用户乘法代替多用户事件。 */
    static byte[] event(long id,long user,long item,long ts,ActionType action) {
        var e = new LegacyBehaviorAccepted(LegacyBehaviorAccepted.TYPE, 1, SOURCE, Long.toString(id),
                LegacyBehaviorAccepted.identity(SOURCE, Long.toString(id)), Origin.BEHAVIOR_POST, PriorPublication.NOT_ATTEMPTED,
                new java.time.format.DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(Instant.ofEpochMilli(ts)),
                new Behavior(Long.toString(user), Long.toString(item), action, 0, null, null, null, ts), null);
        return new LegacyBehaviorCodec().encode(e).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    static void await(BooleanSupplier test, int seconds) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (!test.getAsBoolean()) { assertTrue(System.nanoTime() < end, "有界等待未满足业务断言"); Thread.sleep(100); }
    }
    /** 仅测试集群延长检查点保留窗口，后续事件推进时仍能从指定旧窗口恢复。 */
    static void retainCheckpoints(Configuration config) {
        config.set(CheckpointingOptions.MAX_RETAINED_CHECKPOINTS, 128);
    }

    /** 两个拓扑均限制同一时刻只有一个检查点。跳过可能已在途的一轮，
     * 等下一轮元数据落盘后再用其前一轮，避免取消作业时清理尚未确认的快照。 */
    static String completedCheckpoint(JobClient job, Path directory) throws Exception {
        Path root = directory.resolve(job.getJobID().toString());
        long[] first = {-1};
        Path[] selected = {null};
        await(() -> {
            if (!Files.isDirectory(root)) return false;
            try (var dirs = Files.list(root)) {
                long[] ids = dirs.filter(dir -> dir.getFileName().toString().matches("chk-[0-9]+"))
                        .filter(dir -> Files.isRegularFile(dir.resolve("_metadata")))
                        .mapToLong(dir -> Long.parseLong(dir.getFileName().toString().substring(4)))
                        .sorted().toArray();
                if (ids.length == 0) return false;
                if (first[0] < 0) first[0] = ids[ids.length - 1];
                if (ids.length < 3 || ids[ids.length - 3] <= first[0]) return false;
                selected[0] = root.resolve("chk-" + ids[ids.length - 2]);
                return true;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }, 40);
        return selected[0].toUri().toString();
    }

    static class Kafka extends GenericContainer<Kafka> {
        Kafka() {
            super("apache/kafka:3.7.1"); withExposedPorts(19092);
            withEnv(Map.of("KAFKA_NODE_ID","1","KAFKA_PROCESS_ROLES","broker,controller","KAFKA_CONTROLLER_QUORUM_VOTERS","1@localhost:9093",
                    "KAFKA_LISTENERS","INTERNAL://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093,HOST://0.0.0.0:19092",
                    "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP","INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT,HOST:PLAINTEXT",
                    "KAFKA_INTER_BROKER_LISTENER_NAME","INTERNAL","KAFKA_CONTROLLER_LISTENER_NAMES","CONTROLLER",
                    "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR","1","KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS","0","KAFKA_AUTO_CREATE_TOPICS_ENABLE","false"));
            withCommand("/bin/bash","-c","while [ ! -f /tmp/feature-kafka-start ]; do sleep 0.1; done; . /tmp/feature-kafka-start; exec /etc/kafka/docker/run");
            waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofSeconds(90)));
        }
        @Override protected void containerIsStarting(InspectContainerResponse info) {
            copyFileToContainer(Transferable.of("export KAFKA_ADVERTISED_LISTENERS='INTERNAL://localhost:9092,HOST://" + bootstrap() + "'\n", 0644), "/tmp/feature-kafka-start");
        }
        String bootstrap() { return getHost() + ":" + getMappedPort(19092); }
    }
}
