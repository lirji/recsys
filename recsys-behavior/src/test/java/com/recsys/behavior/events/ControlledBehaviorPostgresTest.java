package com.recsys.behavior.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.BehaviorController;
import com.recsys.common.dto.BehaviorEvent;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import com.recsys.behavior.BehaviorService;
import com.recsys.behavior.events.ControlledBehavior.*;
import com.recsys.common.constant.ActionType;

import static com.recsys.behavior.events.ControlledBehavior.Result.*;

import static org.junit.jupiter.api.Assertions.*;

/** 固定 C15B 逐条提交基线，在同一输入上验证有号重试。 */
@Tag("behavior-reliability")
@Testcontainers
class ControlledBehaviorPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private BehaviorEventsFixture f;
    private List<BehaviorEvent> ratings;

    @BeforeEach void setup() throws Exception {
        f = new BehaviorEventsFixture(PG, true);
        String file = System.getProperty("event1.sample");
        String json = file == null ? """
                [{"userId":72001018,"itemId":73000001,"action":"RATING","value":0.5,"scene":"parallel-batch","ts":1798718400000},
                 {"userId":72001018,"itemId":73000002,"action":"RATING","value":1.0,"scene":"parallel-batch","ts":1798718400001}]
                """ : Files.readString(Path.of(file));
        ratings = List.of(new ObjectMapper().readValue(json, BehaviorEvent[].class));
    }

    private void failSecond() {
        f.jdbc.execute("ALTER TABLE behavior_event_outbox ADD CONSTRAINT fail_second CHECK (behavior_id <> 2)");
    }

    private List<Long> items() {
        return f.jdbc.queryForList("SELECT item_id FROM user_behavior ORDER BY id", Long.class);
    }

    @Test void oldBatchRetryRepeatsCommittedPrefix() {
        var controller = new BehaviorController(f.service());
        failSecond();
        assertThrows(IllegalStateException.class, () -> controller.reportBatch(ratings));
        assertEquals(List.of(73000001L), items());
        controller.reportBatch(ratings);
        assertEquals(List.of(73000001L, 73000001L, 73000002L), items());
        assertEquals(3, f.count("behavior_event_outbox"));
    }

    private void migrate() throws Exception {
        try (var in = new ClassPathResource(BehaviorEventRepository.RECEIPT_MIGRATION).getInputStream()) {
            byte[] sql = in.readAllBytes();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql));
            f.migrate(new String(sql, StandardCharsets.UTF_8), sha);
        }
    }

    private static Grant grant(BehaviorEvent event) {
        return new Grant("scope", "producer", event.userId(), event.itemId());
    }

    private static Result record(BehaviorService service, String key, BehaviorEvent event) {
        return service.recordControlled(grant(event), new ControlledBehavior(key, event));
    }

    private int receipts() {
        return f.jdbc.queryForObject("SELECT count(*) FROM behavior_client_receipt", Integer.class);
    }

    @Test void retryAfterFailureAndLostAcknowledgementAcrossRestart() throws Exception {
        migrate();
        failSecond();
        var service = f.service();
        assertEquals(ACCEPTED, record(service, "a", ratings.getFirst()));
        assertThrows(IllegalStateException.class, () -> record(service, "b", ratings.getLast()));
        assertEquals(1, receipts());
        assertEquals(1, f.count("behavior_event_outbox"));
        assertEquals(List.of(73000001L), items());
        assertEquals(DUPLICATE, record(service, "a", ratings.getFirst()));
        record(service, "b", ratings.getLast()); // 丢弃响应，在全新的服务实例重放整批。
        var restarted = new BehaviorEventsFixture(f.ds).service();
        assertEquals(DUPLICATE, record(restarted, "a", ratings.getFirst()));
        assertEquals(DUPLICATE, record(restarted, "b", ratings.getLast()));
        assertEquals(CONFLICT, record(restarted, "a", ratings.getLast()));
        assertEquals(List.of(73000001L, 73000002L), items());
        assertEquals(2, receipts());
        assertEquals(2, f.count("behavior_event_outbox"));
        assertEquals(2, f.jdbc.queryForObject("""
                SELECT count(*) FROM behavior_client_receipt r JOIN behavior_event_outbox o USING(source_id,behavior_id)
                JOIN user_behavior b ON b.id=r.behavior_id WHERE r.first_result='ACCEPTED'
                AND o.status='READY' AND o.destination=?
                """, Integer.class, BehaviorEventRepository.Destination.LIVE.topic()));
    }

    @Test void receiptFailureRollsBackSourceAndOutbox() throws Exception {
        migrate();
        f.jdbc.execute("ALTER TABLE behavior_client_receipt ADD CONSTRAINT reject_all CHECK (false)");
        var service = f.service();
        assertThrows(IllegalStateException.class, () -> record(service, "a", ratings.getFirst()));
        assertEquals(0, receipts());
        assertEquals(0, f.count("user_behavior"));
        assertEquals(0, f.count("behavior_event_outbox"));
        f.jdbc.execute("ALTER TABLE behavior_client_receipt DROP CONSTRAINT reject_all");
        assertEquals(ACCEPTED, record(service, "a", ratings.getFirst()));
        assertThrows(Exception.class, () -> f.jdbc.update("DELETE FROM behavior_client_receipt"));
    }

    @Test void concurrentWritersPreserveIndependentIntentAndNamespace() throws Exception {
        migrate();
        var event = ratings.getFirst();
        var first = f.service();
        var second = new BehaviorEventsFixture(f.ds).service();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return record(first, "a", event); });
            var right = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return record(second, "a", event); });
            assertEquals(Set.of(ACCEPTED, DUPLICATE), Set.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS)));
        }
        assertEquals(ACCEPTED, record(first, "b", event));
        assertEquals(List.of(event.itemId(), event.itemId()), items());
        assertEquals(2, receipts());
        assertEquals(2, f.count("behavior_event_outbox"));
        var request = new ControlledBehavior("a", event);
        assertEquals(ACCEPTED, first.recordControlled(new Grant("other", "producer", event.userId(), event.itemId()), request));
        assertEquals(ACCEPTED, first.recordControlled(new Grant("scope", "other", event.userId(), event.itemId()), request));
        assertEquals(4, receipts());
    }

    @Test void verifiedClickUsesServerAttributionOnlyOnce() throws Exception {
        migrate();
        var service = f.service();
        var click = f.event(ActionType.CLICK, "x");
        assertEquals(REJECTED, record(service, "a", click));
        f.impression("x");
        assertEquals(ACCEPTED, record(service, "a", click));
        var spoof = new BehaviorEvent(7, 42, ActionType.CLICK, 1, "home", "fake", click.ts(), "x");
        assertEquals(DUPLICATE, record(service, "a", spoof));
        assertEquals(DUPLICATE, record(service, "b", click));
        assertEquals(CONFLICT, record(service, "b", f.event(ActionType.LIKE, "x")));
        assertEquals(REJECTED, record(service, "c", new BehaviorEvent(8, 42, ActionType.CLICK, 1, "home", null, 0, "x")));
        assertEquals("rank:original", f.jdbc.queryForObject("SELECT bucket FROM user_behavior WHERE action='CLICK'", String.class));
        assertEquals(1, f.metrics.get("recsys.click").counter().count());
        assertEquals(1, f.count("behavior_event_outbox"));
        assertEquals(2, receipts());
    }

    @Test void noCaptureInvalidGrantAndReservedExposuresFailClosed() throws Exception {
        migrate();
        var service = f.service();
        var event = ratings.getFirst();
        var request = new ControlledBehavior("a", event);
        assertEquals(REJECTED, service.recordControlled(new Grant("scope", "producer", 8, event.itemId()), request));
        assertEquals(REJECTED, service.recordControlled(new Grant("scope", "producer", event.userId(), 8), request));
        assertEquals(REJECTED, record(service, " ", event));
        assertEquals(REJECTED, record(service, "a", f.event(ActionType.IMPRESSION, null)));
        var id = BehaviorEventRepository.PERSONAL_PREFIX + "x";
        f.impression(id);
        assertEquals(REJECTED, record(service, "a", f.event(ActionType.CLICK, id)));
        var disabled = new BehaviorService(null, null, null, f.metrics);
        assertEquals(REJECTED, record(disabled, "a", event));
        assertEquals(0, receipts());
        assertEquals(0, f.count("behavior_event_outbox"));
        assertEquals(1, f.count("user_behavior"));
    }

    @Test void missingAndDriftedMigrationOnlyBlockControlledWrites() throws Exception {
        var service = f.service();
        var event = ratings.getFirst();
        assertThrows(IllegalStateException.class, () -> record(service, "a", event));
        service.record(event);
        try (var in = new ClassPathResource(BehaviorEventRepository.RECEIPT_MIGRATION).getInputStream()) {
            f.migrate(new String(in.readAllBytes(), StandardCharsets.UTF_8), "0".repeat(64));
        }
        assertThrows(IllegalStateException.class, () -> record(service, "b", event));
        f.repo.verifySchema();
        service.record(event);
        assertEquals(2, f.count("user_behavior"));
        assertEquals(2, f.count("behavior_event_outbox"));
        assertEquals(0, receipts());
    }

    @Test void deadObligationAndClickOwnerCollisionCannotCreateReceipts() throws Exception {
        migrate();
        f.impression("x");
        var service = f.service();
        var click = f.event(ActionType.CLICK, "x");
        service.record(click);
        f.dead(f.lastId());
        assertThrows(IllegalStateException.class, () -> record(service, "a", click));
        f.jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,exposure_id) VALUES(8,42,'IMPRESSION','x')");
        var other = new BehaviorEvent(8, 42, ActionType.CLICK, 1, "home", null, 0, "x");
        assertEquals(REJECTED, record(service, "b", other));
        assertEquals(0, receipts());
        assertEquals(1, f.count("behavior_event_outbox"));
        assertEquals(1, f.metrics.get("recsys.click").counter().count());
    }
}
