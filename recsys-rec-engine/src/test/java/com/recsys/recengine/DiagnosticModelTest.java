package com.recsys.recengine;

import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.OnnxRankService.Identity;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 可控模型检验版本复核与原生推理不响应中断时的隔离。真实 ONNX 对照另由应用测试覆盖。 */
class DiagnosticModelTest {
    private static final String RELEASE = "demo:01234567-1234-1234-1234-123456789012";
    private static final Identity READY = new Identity("a".repeat(64),"b".repeat(64),
            "demo","synthetic-v2",RELEASE,"none","catalog-a");
    private final AtomicReference<Identity> version = new AtomicReference<>(READY);
    private final ResourceAccess auth = mock(ResourceAccess.class);
    private final ObjectMapper json = new ObjectMapper();
    private DiagnosticDecisionController controller;
    private String revision;

    @BeforeEach void authorize() {
        when(auth.actor()).thenReturn("admin");
        when(auth.scope()).thenReturn("demo");
        when(auth.allows("observation","rank-decision/7","view")).thenReturn(true);
    }

    @AfterEach void close() { if (controller != null) controller.close(); }

    private void start(int threads, long timeout, DiagnosticModel.Predictor predictor) {
        controller = new DiagnosticDecisionController(auth,7,RELEASE,new DiagnosticModel(version::get,predictor),threads,timeout);
        revision = call("capabilities","{}").get("revision").asText();
    }

    private JsonNode call(String operation,String body) {
        var request = new MockHttpServletRequest("POST","/api/debug/decisions");
        request.setQueryString("mode="+operation);
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return json.valueToTree(controller.decide(request));
    }

    private JsonNode compare(String rerank) {
        return call("compare","""
                {"mode":"RANK","revision":"%s","fixtureRef":"catalog-a","scene":"feed","size":2,
                 "candidateIds":["9","7","3"],"sides":[{"rank":"onnx","rerank":"none"},{"rank":"v1","rerank":"%s"}]}
                """.formatted(revision,rerank));
    }

    @Test void onlyCompatibleManifestCanBeAdvertisedAndBothDimensionsCannotChange() {
        var calls = new AtomicInteger();
        start(2,1000,x -> {calls.incrementAndGet(); return new float[x.length];});
        assertEquals(ErrorCode.BAD_REQUEST,assertThrows(PublicHttpException.class,()->compare("diversity")).errorCode());
        for (var incompatible : Arrays.asList(null,
                new Identity("a","b","other","synthetic-v2",RELEASE,"none","catalog-a"),
                new Identity("a","b","demo","real",RELEASE,"none","catalog-a"),
                new Identity("a","b","demo","synthetic-v2","stale","none","catalog-a"),
                new Identity("a","b","demo","synthetic-v2",RELEASE,"old","catalog-a"),
                new Identity("a","b","demo","synthetic-v2",RELEASE,"none","other"))) {
            version.set(incompatible);
            var caps = call("capabilities","{}");
            assertEquals("[\"v1\"]",caps.at("/options/0/ranks").toString());
            assertNotEquals(revision,caps.get("revision").asText());
            assertEquals(ErrorCode.CONFLICT,assertThrows(PublicHttpException.class,()->compare("none")).errorCode());
        }
        assertEquals(0,calls.get());
    }

    @Test void artifactChangeDuringInferenceDiscardsBothSides() {
        start(2,1000,x -> {
            version.set(new Identity("c".repeat(64),"d".repeat(64),"demo","synthetic-v2",RELEASE,"none","catalog-a"));
            return new float[x.length];
        });
        assertEquals(ErrorCode.CONFLICT,assertThrows(PublicHttpException.class,()->compare("none")).errorCode());
    }

    @Test void malformedScoresCannotBecomeRuleFallbackOrComparableResults() {
        var output = new AtomicReference<float[]>();
        start(4,1000,x -> output.get());
        for (var invalid : List.of(new float[]{1},new float[4],new float[]{0,Float.NaN,0},new float[]{0,0,2})) {
            output.set(invalid);
            var batch = compare("none");
            assertEquals("UNAVAILABLE",batch.at("/sides/0/status").asText());
            assertEquals("none",batch.at("/sides/0/served").asText());
            assertEquals("OK",batch.at("/sides/1/status").asText());
            assertFalse(batch.has("diff"));
        }
        output.set(new float[]{.5f,.5f,.9f});
        var valid = compare("none");
        assertEquals("3",valid.at("/sides/0/items/0/itemId").asText());
        assertEquals("9",valid.at("/sides/0/items/1/itemId").asText());
        assertEquals(3,valid.get("diff").size());
        assertEquals(READY.artifact(),valid.at("/sides/0/artifact").asText());
    }

    @Test void lateFirstSideLeavesCompletedPeerAndHistoryUntouched() {
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        start(2,350,x -> {
            calls.incrementAndGet();
            hold(release);
            return new float[x.length];
        });
        try {
            var result = compare("none");
            assertEquals("TIMEOUT",result.at("/sides/0/status").asText());
            assertEquals("OK",result.at("/sides/1/status").asText());
            assertFalse(result.has("diff"));
            release.countDown();
            assertEquals(result,call("history","{\"batchId\":"+result.get("batchId")+"}"));
            assertEquals(1,calls.get());
        } finally {
            release.countDown();
        }
    }

    @Test void blockedNativeCallKeepsItsSlotAndNoRequestThreadRunsInference() {
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<String>();
        start(1,300,x -> {
            worker.set(Thread.currentThread().getName());
            hold(release);
            return new float[x.length];
        });
        try {
            var first = compare("none");
            assertTrue(worker.get().startsWith("diagnostic-side-"));
            assertEquals("TIMEOUT",first.at("/sides/0/status").asText());
            assertEquals("REJECTED",first.at("/sides/1/status").asText());
            var busy = assertThrows(PublicHttpException.class,() -> compare("none"));
            assertEquals(ErrorCode.TOO_MANY_REQUESTS,busy.errorCode());
        } finally {
            release.countDown();
        }
    }

    @Test void secondSideDoesNotReceiveAnotherTimeoutPeriod() throws Exception {
        var cancelled = new CountDownLatch(1);
        var entered = new CountDownLatch(2);
        try (var workers = new DiagnosticWorkers(2,400)) {
            var sides = workers.run(List.of("a","b"),"input",strategy -> {
                entered.countDown();
                try {
                    if (strategy.equals("a")) {
                        try {
                            new CountDownLatch(1).await(3,TimeUnit.SECONDS);
                        } finally {
                            cancelled.countDown();
                        }
                    } else {
                        // 仅在首侧超时后才可能完成，逐侧重新计时会错误地返回成功。
                        cancelled.await(3,TimeUnit.SECONDS);
                        Thread.sleep(40);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new DiagnosticComparisons.Side(strategy,strategy,"EMPTY",null,"v","input",List.of(),List.of());
            });
            assertEquals(0,entered.getCount());
            assertEquals("TIMEOUT",sides.getFirst().status());
            assertEquals("TIMEOUT",sides.getLast().status());
            assertTrue(cancelled.await(2,TimeUnit.SECONDS));
        }
    }

    private static void hold(CountDownLatch release) {
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime()<end) {
            try {
                if (release.await(50,TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException ignored) {
                // 模拟不可中断的原生调用，测试仍设硬性退出上限。
            }
        }
    }

    @Test void sameRankRunsOnceAndDiffIncludesHiddenCandidates() {
        var calls = new AtomicInteger();
        start(2,1000,x -> { calls.incrementAndGet(); return new float[]{1,.9f,.5f}; });
        var batch = call("compare","""
                {"mode":"RANK","revision":"%s","fixtureRef":"catalog-a","scene":"feed","size":2,
                 "candidateIds":["7","9","3"],"sides":[{"rank":"onnx","rerank":"mmr"},{"rank":"onnx","rerank":"dpp"}]}
                """.formatted(revision));
        assertEquals(1,calls.get());
        assertTrue(batch.get("comparable").asBoolean());
        assertEquals(3,batch.get("diff").size());
        assertEquals("onnx/mmr",batch.at("/sides/0/served").asText());
        assertEquals("onnx/dpp",batch.at("/sides/1/served").asText());
        assertEquals("9",batch.at("/sides/0/items/1/itemId").asText());
        assertEquals("3",batch.at("/sides/1/items/1/itemId").asText());
    }
}
