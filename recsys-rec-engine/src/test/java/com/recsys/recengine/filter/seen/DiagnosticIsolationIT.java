package com.recsys.recengine.filter.seen;

import com.fasterxml.jackson.databind.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.recengine.DiagnosticBoundary;
import com.recsys.recengine.DiagnosticDecisionController;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static com.recsys.recengine.filter.seen.SeenRecoveryFixture.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 独占存储，先验证真实行为消费能改变每项探针，再停掉监听器检查诊断期间的增量。 */
@Testcontainers
class DiagnosticIsolationIT {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final KafkaFixture KAFKA = new KafkaFixture();
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    private final String stream = topic(), consumer = group();
    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mvc;
    private DiagnosticDecisionController controller;

    @AfterEach void closeWorkers() { if (controller != null) controller.close(); }

    @AfterAll static void closeClient() { closeObserver(); }

    private record Probe(List<Map<String,Object>> rows, long end, Long committed, Set<String> keys,
                         Set<String> members, String dirty) {}

    private Probe probe(SeenRecoveryFixture f, SeenRecoveryFixture.Runtime runtime) throws Exception {
        var tp = new TopicPartition(stream,0);
        try (var a = admin(KAFKA.bootstrap())) {
            long end = a.listOffsets(Map.of(tp, OffsetSpec.latest())).partitionResult(tp).get(5,TimeUnit.SECONDS).offset();
            String info = REDIS.execInContainer("redis-cli","INFO","persistence").getStdout();
            return new Probe(f.jdbc.queryForList("SELECT xmin::text AS version, row_to_json(s)::text AS body FROM seen_record s"),
                    end,offset(KAFKA.bootstrap(),consumer,stream,0),runtime.redis.keys("*"),
                    runtime.redis.opsForSet().members("seen:1"),
                    info.lines().filter(s -> s.startsWith("rdb_changes_since_last_save:")).findFirst().orElseThrow());
        }
    }

    private JsonNode request(String mode, String body, int expected) throws Exception {
        var response = mvc.perform(post("/api/debug/decisions?mode="+mode).contentType("application/json").content(body))
                .andExpect(status().is(expected)).andExpect(header().string("Cache-Control","no-store"))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    @Test void parallelRequestsAndHistoryLeaveBusinessProbesUnchanged() throws Exception {
        var f = new SeenRecoveryFixture(PG);
        String broker = KAFKA.bootstrap();
        topic(broker,stream,1);
        awaitCoordinator(broker,consumer);
        try (var runtime = f.runtime(broker,stream,consumer,REDIS.getHost(),REDIS.getMappedPort(6379))) {
            runtime.initialize();
            var empty = probe(f,runtime);
            send(broker,stream,0,null,"{\"userId\":1,\"itemId\":2,\"action\":\"CLICK\"}".getBytes(StandardCharsets.UTF_8));
            runtime.listener.start();
            await(() -> Objects.equals(1L,offset(broker,consumer,stream,0)),30);
            runtime.listener.stop();
            var baseline = probe(f,runtime);
            assertEquals(1,baseline.rows.size());
            assertEquals(Set.of("2"),baseline.members);
            assertEquals(empty.end+1,baseline.end);
            assertNotEquals(empty.committed,baseline.committed);
            assertNotEquals(empty.dirty,baseline.dirty);
            var auth = mock(ResourceAccess.class);
            when(auth.actor()).thenReturn("admin");
            when(auth.scope()).thenReturn("demo");
            when(auth.allows(eq("observation"),anyString(),eq("view"))).thenReturn(true);
            controller = new DiagnosticDecisionController(auth,7,"demo:01234567-1234-1234-1234-123456789012");
            mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new DiagnosticBoundary(true)).build();
            String revision = request("capabilities","{}",200).get("revision").asText();
            String body = """
                    {"mode":"FEED","revision":"%s","fixtureRef":"catalog-a","scene":"feed",
                     "size":3,"sides":[{"scenarioRef":"positions-only"}]}
                    """.formatted(revision);
            var batch = request("compare",body,200);
            String history = "{\"batchId\":"+batch.get("batchId")+"}";
            assertEquals(batch,request("history",history,200));
            request("compare",body.replace("{\"mode\"","{\"source\":\"REAL\",\"mode\""),400);
            var pool = Executors.newFixedThreadPool(4);
            try {
                // 卡在首个请求的返回前复核，模拟客户端超时后重试，再让迟到的请求看到撤权。
                var waiting = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var checks = new java.util.concurrent.atomic.AtomicInteger();
                when(auth.allows("observation","ad-decision/7","view")).thenAnswer(call -> {
                    if (checks.incrementAndGet() != 2) return true;
                    waiting.countDown();
                    assertTrue(release.await(10,TimeUnit.SECONDS));
                    return false;
                });
                var late = pool.submit(() -> request("compare",body,403));
                try {
                    assertTrue(waiting.await(5,TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class, () -> late.get(10,TimeUnit.MILLISECONDS));
                    assertEquals(batch.get("inputDigest"),request("compare",body,200).get("inputDigest"));
                } finally {
                    release.countDown();
                }
                late.get(5,TimeUnit.SECONDS);
                var jobs = new ArrayList<Future<JsonNode>>();
                for (int i=0;i<16;i++) jobs.add(pool.submit(() -> request("compare",body,200)));
                for (var job : jobs) assertEquals(batch.get("inputDigest"),job.get(10,TimeUnit.SECONDS).get("inputDigest"));
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
            }
            when(auth.allows(eq("observation"),anyString(),eq("view"))).thenReturn(false);
            request("history",history,403);
            assertEquals(baseline,probe(f,runtime));
        }
    }
}
