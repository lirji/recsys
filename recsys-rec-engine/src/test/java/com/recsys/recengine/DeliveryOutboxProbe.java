package com.recsys.recengine;

import com.recsys.common.behavior.LegacyBehaviorAccepted;
import com.recsys.common.constant.ActionType;
import com.recsys.platform.behavior.LegacyBehaviorCodec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 在本轮独占库中核对点击源行和行为服务实际发布的 LIVE 事件。 */
final class DeliveryOutboxProbe {
    private DeliveryOutboxProbe() {}

    /** 复用行为服务原始迁移及其摘要校验，不引入行为服务模块依赖。 */
    static void migrate(Connection connection) throws Exception {
        var bytes = Files.readAllBytes(Path.of("../recsys-behavior/src/main/resources/db/behavior-events",
                "V001__behavior_event_delivery.sql"));
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        try (var sql = connection.createStatement()) {
            sql.execute("SET recsys.migration_sha256='" + sha + "'");
            sql.execute(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /** HTTP 返回时源行和发件箱应已一起提交，仅发布确认允许异步完成。 */
    static String verify(JdbcTemplate jdbc, String exposureId) throws Exception {
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM user_behavior WHERE action='CLICK' AND exposure_id=?",
                Integer.class, exposureId));
        // 不预先筛选成功状态，缺行、重复捕获及错误投到历史流都不能被等待掩盖。
        String eventId = jdbc.queryForObject("""
                SELECT b.user_id, b.item_id, b.bucket, b.scene, o.event_id, o.partition_key, o.wire_payload_json
                FROM user_behavior b JOIN behavior_event_outbox o ON o.behavior_id=b.id
                WHERE b.action='CLICK' AND b.exposure_id=?
                """, (row, index) -> {
            var event = new LegacyBehaviorCodec().decode(row.getString("partition_key"), row.getString("wire_payload_json"));
            assertEquals(LegacyBehaviorAccepted.Origin.BEHAVIOR_POST, event.origin());
            assertEquals(row.getString("event_id"), event.eventId());
            var click = event.behavior();
            assertEquals(ActionType.CLICK, click.action());
            assertEquals(exposureId, click.exposureId());
            assertEquals(row.getString("user_id"), click.userId());
            assertEquals(row.getString("item_id"), click.itemId());
            assertEquals(row.getString("bucket"), click.bucket());
            assertEquals(row.getString("scene"), click.scene());
            return event.eventId();
        }, exposureId);
        assertNotNull(eventId);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String status;
        while (true) {
            status = jdbc.queryForObject("""
                    SELECT status FROM behavior_event_outbox
                    WHERE event_id=? AND destination=? AND capture_reason='ONLINE_ACCEPT'
                    """, String.class, eventId, LegacyBehaviorAccepted.LIVE_TOPIC);
            if ("PUBLISHED".equals(status) || "DEAD".equals(status) || System.nanoTime() >= deadline) break;
            Thread.sleep(100);
        }
        assertEquals("PUBLISHED", status, "等待行为服务确认 LIVE 点击发布");
        return eventId;
    }
}
