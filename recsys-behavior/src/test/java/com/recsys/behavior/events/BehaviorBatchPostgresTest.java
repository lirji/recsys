package com.recsys.behavior.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.behavior.BehaviorBatchController;
import com.recsys.behavior.BehaviorController;
import com.recsys.behavior.BehaviorService;
import com.recsys.platform.security.InternalSecurityConfig;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.security.MethodSecurityConfig;
import com.recsys.platform.security.ResourceAccess;
import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.protocol.Consistency;
import com.lrj.authz.protocol.ResourceRef;
import com.lrj.authz.protocol.SubjectRef;
import com.recsys.platform.web.GlobalExceptionHandler;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.MethodValidationPostProcessor;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实内部令牌、安全链、MVC、隔离 PG 和可靠发件表验证两版请求；重启时仅保留数据库。 */
@Tag("behavior-reliability")
@Testcontainers
class BehaviorBatchPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/api/behavior/v2/batch";
    private static final String LEGACY = "/api/behavior/batch";
    private static final String ENABLED = "recsys.behavior.v2.enabled=true";
    private final String secret = UUID.randomUUID().toString();
    private BehaviorEventsFixture f;
    private String token;

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Web {}

    @BeforeEach void setup() throws Exception {
        f = new BehaviorEventsFixture(PG, true);
        var sql = new ClassPathResource(BehaviorEventRepository.RECEIPT_MIGRATION).getContentAsByteArray();
        var sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sql));
        f.migrate(new String(sql, StandardCharsets.UTF_8), sha);
        token = sign("reporter", "BEHAVIOR_REPORT", "edge");
    }

    private String sign(String subject, String roles, String scene) {
        return InternalToken.mint(subject, roles, scene, 300, Instant.now().getEpochSecond(), secret);
    }

    interface Scenario { void check(MockMvc mvc) throws Exception; }

    private void run(BehaviorService service, Scenario scenario, String... properties) {
        var ids = LongStream.rangeClosed(73000001, 73001000).mapToObj(Long::toString).collect(Collectors.joining(","));
        // 只授予隔离样本对象。专用批量身份仍走 v2 自己的 grants。
        var engine = org.mockito.Mockito.mock(AuthzEngine.class);
        org.mockito.Mockito.when(engine.check(SubjectRef.user("operator"), "report",
                ResourceRef.of("console_user", ResourceAccess.objectId("lab", "72001018")),
                Consistency.fullyConsistent())).thenReturn(true);
        new WebApplicationContextRunner()
                .withBean(AuthzEngine.class, () -> engine)
                .withUserConfiguration(MethodSecurityConfig.class, ResourceAccess.class)
                .withUserConfiguration(Web.class, InternalSecurityConfig.class, BehaviorController.class,
                        BehaviorBatchController.class, GlobalExceptionHandler.class)
                .withBean(ObjectMapper.class, () -> JSON)
                .withBean(MethodValidationPostProcessor.class)
                .withBean(BehaviorService.class, () -> service)
                .withPropertyValues("recsys.security.internal-secret=" + secret, "recsys.integration.scope=lab",
                        "recsys.behavior.v2.grants[reporter].user-id=72001018",
                        "recsys.behavior.v2.grants[reporter].item-ids=" + ids)
                .withPropertyValues(properties)
                .run(context -> scenario.check(MockMvcBuilders.webAppContextSetup(context)
                        .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build()));
    }

    private JsonNode send(MockMvc mvc, String path, String body, String auth, int expected) throws Exception {
        var req = post(path).accept("application/json").contentType("application/json").content(body);
        if (auth != null) req.header("X-Internal-Auth", auth);
        var bytes = mvc.perform(req).andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray();
        return JSON.readTree(bytes);
    }

    private static String sample(String name) throws Exception {
        return new ClassPathResource("behavior-v2/" + name + ".json").getContentAsString(StandardCharsets.UTF_8);
    }

    private static String legacy(String size) throws Exception {
        var root = System.getProperty("event2.samples");
        if (root != null) return Files.readString(Path.of(root, "batch-" + size + ".json"));
        var source = (ObjectNode) JSON.readTree(sample("success.request")).get(0);
        source.remove("clientEventId");
        var items = JSON.createArrayNode();
        if (size.equals("null-entry")) return items.add(source).addNull().add(source).toString();
        for (int i = 0; i < Integer.parseInt(size); i++) items.add(source.deepCopy().put("itemId", 73000001 + i));
        return items.toString();
    }

    private static String numbered(String size) throws Exception {
        var items = (ArrayNode) JSON.readTree(legacy(size));
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).isObject()) ((ObjectNode) items.get(i)).put("clientEventId", "id-" + i);
        }
        return items.toString();
    }

    private void counts(int sources, int receipts) {
        assertEquals(sources, f.count("user_behavior"));
        assertEquals(sources, f.count("behavior_event_outbox"));
        assertEquals(receipts, f.jdbc.queryForObject("""
                SELECT count(*) FROM behavior_client_receipt r
                JOIN behavior_event_outbox o USING(source_id,behavior_id)
                JOIN user_behavior u ON u.id=r.behavior_id WHERE o.status='READY'
                """, Integer.class));
    }

    @Test void defaultsAndMissingCaptureFailClosed() {
        run(f.service(), mvc -> assertEquals("NOT_FOUND",
                send(mvc, PATH, sample("success.request"), token, 404).path("code").asText()));
        run(f.service(), mvc -> send(mvc, PATH, sample("success.request"), token, 503),
                ENABLED, "recsys.security.enabled=false");
        run(new BehaviorService(null, null, null, f.metrics), mvc -> assertEquals("SERVICE_UNAVAILABLE",
                send(mvc, PATH, sample("success.request"), token, 503).path("code").asText()), ENABLED);
        counts(0, 0);
    }

    @Test void authenticationAndPermissionsCoverEntireBatch() {
        run(f.service(), mvc -> {
            String batch = numbered("2");
            send(mvc, PATH, batch, null, 401);
            send(mvc, PATH, batch, "invalid", 401);
            for (String auth : List.of(sign("reporter", "ADMIN", "edge"), sign("other", "BEHAVIOR_REPORT", "edge"),
                    sign("reporter", "BEHAVIOR_REPORT", "service"))) {
                assertEquals("FORBIDDEN", send(mvc, PATH, batch, auth, 403).path("code").asText());
            }
            for (String field : List.of("userId", "itemId")) {
                var altered = JSON.readTree(batch);
                ((ObjectNode) altered.get(1)).put(field, 54);
                send(mvc, PATH, altered.toString(), token, 403);
            }
            counts(0, 0);
        }, ENABLED);
    }

    @Test void malformedTailNeverCommitsPrefixAndThousandItemsAreAccepted() {
        run(f.service(), mvc -> {
            String two = numbered("2");
            for (String bad : List.of(numbered("0"), numbered("1001"), numbered("null-entry"),
                    two + "[]", two.replace("73000002", "73000002.5"),
                    two.replace("\"id-1\"", "\"id-1\",\"scope\":\"x\""),
                    two.replace("\"id-1\"", "\"id-1\",\"clientEventId\":\"x\""),
                    two.replace("\"id-1\"", "null"), two.replace("\"id-1\"", "1"))) {
                assertEquals("BAD_REQUEST", send(mvc, PATH, bad, token, 400).path("code").asText());
            }
            send(mvc, PATH, " ".repeat(1048577), token, 413);
            counts(0, 0);
            var data = send(mvc, PATH, numbered("1000"), token, 200).get("data");
            assertEquals(1000, data.get("total").asInt());
            for (int i = 0; i < 1000; i++) {
                var row = data.get("results").get(i);
                assertEquals(i, row.get("index").asInt());
                assertEquals("id-" + i, row.get("clientEventId").asText());
                assertEquals("ACCEPTED", row.get("status").asText());
            }
            counts(1000, 1000);
        }, ENABLED);
    }

    @Test void thousandIdenticalEventsAndReplayProduceOneObligation() {
        run(f.service(), mvc -> {
            var item = JSON.readTree(sample("success.request")).get(0);
            var batch = JSON.createArrayNode();
            for (int i = 0; i < 1000; i++) batch.add(item);
            for (int round = 0; round < 2; round++) {
                var rows = send(mvc, PATH, batch.toString(), token, 200).at("/data/results");
                assertEquals(1000, rows.size());
                for (int i = 0; i < rows.size(); i++) {
                    assertEquals(i, rows.get(i).get("index").asInt());
                    assertEquals(round == 0 && i == 0 ? "ACCEPTED" : "DUPLICATE", rows.get(i).get("status").asText());
                }
                counts(1, 1);
            }
        }, ENABLED);
    }

    @Test void sameIdConflictAndDuplicateAreDifferentFromNewRating() {
        run(f.service(), mvc -> {
            for (String name : List.of("success", "conflict")) {
                assertEquals(JSON.readTree(sample(name + ".response")),
                        send(mvc, PATH, sample(name + ".request"), token, 200));
            }
            var entry = (ObjectNode) JSON.readTree(sample("success.request")).get(0);
            var another = entry.deepCopy().put("clientEventId", "new");
            var bad = entry.deepCopy().put("clientEventId", "invalid").put("action", "IMPRESSION");
            var batch = JSON.createArrayNode().add(entry).add(another).add(another).add(bad);
            var rows = send(mvc, PATH, batch.toString(), token, 200).at("/data/results");
            assertEquals("DUPLICATE", rows.get(0).path("status").asText());
            assertEquals("ACCEPTED", rows.get(1).path("status").asText());
            assertEquals("ALREADY_COMMITTED", rows.get(2).path("reasonCode").asText());
            assertEquals("REJECTED", rows.get(3).path("status").asText());
            assertEquals("INVALID_EVENT", rows.get(3).path("reasonCode").asText());
            counts(2, 2);
        }, ENABLED);
    }

    @Test void unknownDoesNotAbortFollowingIndependentTransaction() throws Exception {
        f.jdbc.execute("ALTER TABLE behavior_event_outbox ADD CONSTRAINT fail_second CHECK (behavior_id <> 2)");
        run(f.service(), mvc -> {
            var items = (ArrayNode) JSON.readTree(sample("unknown.request"));
            items.add(((ObjectNode) items.get(0)).deepCopy().put("clientEventId", "e3"));
            var rows = send(mvc, PATH, items.toString(), token, 200).at("/data/results");
            assertEquals("ACCEPTED", rows.get(0).get("status").asText());
            assertEquals("UNKNOWN", rows.get(1).get("status").asText());
            assertEquals("ACCEPTED", rows.get(2).get("status").asText());
            counts(2, 2);
        }, ENABLED);
    }

    @Test void recoverSecondFailureAndLostResponseAcrossContextRestart() throws Exception {
        f.jdbc.execute("ALTER TABLE behavior_event_outbox ADD CONSTRAINT fail_second CHECK (behavior_id <> 2)");
        String batch = sample("unknown.request");
        run(f.service(), mvc -> {
            assertEquals(JSON.readTree(sample("unknown.response")), send(mvc, PATH, batch, token, 200));
            counts(1, 1);
            // 单独补交未知项，模拟客户端在提交后未收到回执。
            mvc.perform(post(PATH).contentType("application/json").header("X-Internal-Auth", token)
                    .content("[" + JSON.readTree(batch).get(1) + "]"));
            counts(2, 2);
        }, ENABLED);
        run(new BehaviorEventsFixture(f.ds).service(), mvc -> {
            var rows = send(mvc, PATH, batch, token, 200).at("/data/results");
            assertEquals("DUPLICATE", rows.get(0).get("status").asText());
            assertEquals("DUPLICATE", rows.get(1).get("status").asText());
            counts(2, 2);
        }, ENABLED);
    }

    @Test void legacyBatchChecksEveryObjectBeforeWriting() {
        run(f.service(), mvc -> {
            var admin = sign("operator", "ADMIN", "edge");
            send(mvc, LEGACY, legacy("1"), token, 403);
            send(mvc, LEGACY, legacy("1"), sign("operator", "USER", "edge"), 403);
            send(mvc, LEGACY, legacy("1001"), admin, 403);
            send(mvc, LEGACY, legacy("0"), admin, 403);
            var mixed = (ArrayNode) JSON.readTree(legacy("2"));
            ((ObjectNode) mixed.get(1)).put("userId", 72001019);
            send(mvc, LEGACY, mixed.toString(), admin, 403);
            counts(0, 0);
            for (int size : List.of(1, 2, 1000)) {
                var reply = send(mvc, LEGACY, legacy(Integer.toString(size)), admin, 200);
                assertTrue(reply.get("ok").asBoolean());
                assertEquals(size, reply.get("count").asInt());
            }
            counts(1003, 0);
            send(mvc, LEGACY, legacy("null-entry"), admin, 403);
            counts(1003, 0);
        });
    }
}
