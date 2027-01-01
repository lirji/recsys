package com.recsys.streaming.reliable;

import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.common.constant.ActionType;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static com.recsys.streaming.reliable.FeatureFixture.*;

/** 时间/来源/坐标边界；没有Kafka/Redis副作用的坏参数必须先拒绝。 */
@Tag("streaming-reliability")
class FeatureWireTest {
    FeatureSettings settings(boolean live) {
        return new FeatureSettings("local", live ? LegacyBehaviorAccepted.LIVE_TOPIC : "legacy", "group", UUID.randomUUID().toString(),
                "test", live ? SOURCE : null, live, "file:///tmp/checkpoints", null, "local", 6379, "unused", "unused", "unused",
                4000, 1000, 100, 60_000, 1000, 100, "source");
    }
    static ConsumerRecord<byte[], byte[]> record(byte[] key, byte[] value, long offset, long timestamp) {
        return new ConsumerRecord<>("topic", 0, offset, timestamp, TimestampType.CREATE_TIME, key.length, value.length, key, value,
                new org.apache.kafka.common.header.internals.RecordHeaders(), Optional.empty());
    }
    /** 与 SQL、训练共读 v2 样本。传输层缺少数值属于坏包，不得当成零分成功确认。 */
    @Test void v2FeedbackContractMatchesWireForEveryNumericValue() throws Exception {
        var json = FeatureWire.mapper();
        var contract = json.readTree(java.nio.file.Path.of("../contracts/feedback-v2.json").toFile());
        var s = settings(false);
        var wire = new FeatureWire(new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), null, false,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), s.maxEvents(),
                s.sourceIdentity(), contract.get("version").asText()));
        int offset = 0;
        for (var sample : contract.get("cases")) {
            var body = json.createObjectNode().put("userId", 1).put("itemId", 2).put("ts", 1000)
                    .put("action", sample.get("action").asText());
            body.set("value", sample.get("value"));
            var raw = record(new byte[0], json.writeValueAsBytes(body), offset++, 1000);
            if (sample.get("value").isNull()) {
                assertThrows(IllegalArgumentException.class, () -> wire.decode(raw));
            } else {
                var event = wire.decode(raw);
                assertEquals(sample.get("weight").asDouble(), event.weight, sample.toString());
                assertEquals(event.weight > 0, event.positive);
            }
            System.out.printf("EVENT3 wire offset=%d input=%s result=%s%n", raw.offset(), sample,
                    sample.get("value").isNull() ? "INVALID" : sample.get("weight"));
        }
    }

    @Test void v2ChangesCheckpointIdentityAndIgnoresWeakSignals() {
        var s = settings(false);
        var v2 = new FeatureSettings(s.kafka(), s.topic(), s.group(), s.projection(), s.namespace(), null, false,
                s.checkpointDir(), null, s.redisHost(), s.redisPort(), s.pgUrl(), s.pgUser(), s.pgPassword(),
                s.windowMs(), s.slideMs(), s.disorderMs(), s.freshnessMs(), s.checkpointMs(), s.maxEvents(),
                s.sourceIdentity(), "v2");
        assertNotEquals(s.fingerprint(), v2.fingerprint());
        var decoder = new FeatureWire(v2);
        long now = System.currentTimeMillis();
        for (var action : ActionType.values()) {
            var body = ("""
                    {"userId":1,"itemId":2,"ts":%d,"action":"%s","value":-1}
                    """).formatted(now, action).getBytes(StandardCharsets.UTF_8);
            var event = decoder.decode(record(new byte[0], body, 1, now));
            assertEquals(action == ActionType.CLICK || action == ActionType.LIKE, event.positive);
            assertEquals(action == ActionType.CLICK ? 1 : action == ActionType.LIKE ? 2 : 0, event.weight);
        }
        for (double value : new double[]{-1, 3.9, 4, 5, 6}) {
            var body = ("""
                    {"userId":1,"itemId":2,"ts":%d,"action":"RATING","value":%s}
                    """).formatted(now, value).getBytes(StandardCharsets.UTF_8);
            var raw = record(new byte[0], body, 1, now);
            assertTrue(new FeatureWire(s).decode(raw).positive);
            var event = decoder.decode(raw);
            assertEquals(value >= 4 && value <= 5, event.positive);
            assertEquals(event.positive ? value : 0, event.weight);
        }
    }

    @Test void liveUsesStableEventIdentityWhileLegacyUsesFullCoordinate() {
        long now = System.currentTimeMillis(); var live = new FeatureWire(settings(true)); byte[] bytes = event(1, 2, now, ActionType.LIKE);
        assertEquals(live.decode(record("1".getBytes(), bytes, 1, now)).id, live.decode(record("1".getBytes(), bytes, 2, now)).id);
        assertEquals(2d, live.decode(record("1".getBytes(), bytes, 1, now)).weight);
        var legacy = new FeatureWire(settings(false)); byte[] old = ("{\"userId\":1,\"itemId\":9223372036854775807,\"ts\":" + now + ",\"action\":\"CLICK\",\"value\":0}").getBytes(StandardCharsets.UTF_8);
        assertNotEquals(legacy.decode(record(new byte[0], old, 1, now)).id, legacy.decode(record(new byte[0], old, 2, now)).id);
        assertEquals(Long.MAX_VALUE, legacy.decode(record(new byte[0], old, 1, now)).itemId);
    }
    @Test void poisonSourceKeyHistoryUnknownVersionAndFutureSkewFailClosed() {
        long now = System.currentTimeMillis(); var wire = new FeatureWire(settings(true)); byte[] bytes = event(1, 2, now, ActionType.CLICK);
        assertThrows(IllegalArgumentException.class, () -> wire.decode(record("2".getBytes(), bytes, 1, now)));
        for (String bad : new String[]{new String(bytes).replace(SOURCE, UUID.randomUUID().toString()),
                new String(bytes).replace("\"schemaVersion\":1", "\"schemaVersion\":2"), "{}", "[]", new String(bytes) + "{}"})
            assertThrows(IllegalArgumentException.class, () -> wire.decode(record("1".getBytes(), bad.getBytes(StandardCharsets.UTF_8), 1, now)));
        var legacy = new FeatureWire(settings(false));
        assertThrows(IllegalArgumentException.class, () -> legacy.decode(record(new byte[0],
                ("{\"userId\":1,\"itemId\":2,\"ts\":" + (now + 30_001) + ",\"action\":\"CLICK\",\"value\":0}").getBytes(), 1, now)));
    }
    @Test void missingMandatoryIdentityAndReservedHistoryFailBeforeConnecting() {
        assertThrows(IllegalArgumentException.class, () -> ReliableFeatureJob.run(java.util.Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ReliableFeatureJob.run(java.util.Map.of("topic", LegacyBehaviorAccepted.HISTORY_TOPIC)));
        assertEquals(com.recsys.common.constant.RedisKeys.RT_HOT_RECALL, com.recsys.common.constant.RedisKeys.realtimeHot(""));
        assertEquals("isolated:hot", com.recsys.common.constant.RedisKeys.realtimeHot("isolated"));
    }
}
