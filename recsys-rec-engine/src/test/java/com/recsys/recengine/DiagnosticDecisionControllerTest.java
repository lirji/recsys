package com.recsys.recengine;

import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiagnosticDecisionControllerTest {
    private final ResourceAccess access = mock(ResourceAccess.class);
    private final String release = "demo:01234567-1234-1234-1234-123456789012";
    private final DiagnosticDecisionController controller = new DiagnosticDecisionController(access,7,release);
    private final ObjectMapper json = new ObjectMapper();
    private String revision;

    @AfterEach void stop() { controller.close(); }

    @BeforeEach void authorize() {
        when(access.actor()).thenReturn("admin-1");
        when(access.scope()).thenReturn("demo");
        when(access.allows(eq("observation"),anyString(),eq("view"))).thenReturn(true);
        var caps = send("capabilities","{}");
        assertEquals(6,caps.get("options").size());
        revision = caps.get("revision").asText();
    }

    private JsonNode send(String operation, String body) {
        var request = new MockHttpServletRequest("POST","/api/debug/decisions");
        request.setQueryString("mode="+operation);
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return json.valueToTree(controller.decide(request));
    }

    private String command(String mode, String sides) {
        boolean ads = mode.equals("ADS");
        return """
            {"revision":"%s","mode":"%s","scene":"%s","fixtureRef":"%s","size":3,"sides":%s}
            """.formatted(revision,mode,ads?"search":"feed",ads?"auction-a":"catalog-a",sides);
    }

    @Test void syntheticModesAndReplayUseOnlyAuthorizedInputs() {
        var rank = send("compare",command("RANK","""
                [{"rank":"v1","rerank":"none"},{"rank":"v1","rerank":"diversity"}]
                """));
        assertTrue(rank.path("comparable").asBoolean());
        assertEquals("9",rank.at("/sides/0/items/1/itemId").asText());
        assertEquals("3",rank.at("/sides/1/items/1/itemId").asText());
        var recall = send("compare",command("RECALL","[{\"channel\":\"I2I\"},{\"channel\":\"SWING\"}]"));
        assertEquals(.5,recall.at("/diff/jaccard").doubleValue());
        var natural = send("compare",command("NATURAL","[{\"rank\":\"v1\",\"rerank\":\"none\"}]"));
        assertFalse(natural.has("diff"));
        var ad = send("compare",command("ADS","[{\"scenarioRef\":\"single-cpc\"}]"));
        assertTrue(ad.at("/sides/0/items/0/simulated").asBoolean());
        var feed = send("compare",command("FEED","[{\"scenarioRef\":\"positions-only\"}]"));
        assertTrue(feed.at("/sides/0/items/1/simulated").asBoolean());
        for (String sensitive : List.of("exposureId","adId","bid","token","admin-1","userId"))
            assertFalse(feed.toString().contains(sensitive));
        String history = "{\"batchId\":"+feed.get("batchId")+"}";
        assertEquals(feed,send("history",history));
        when(access.actor()).thenReturn("admin-2");
        assertEquals(ErrorCode.NOT_FOUND,assertThrows(PublicHttpException.class,()->send("history",history)).errorCode());
        when(access.actor()).thenReturn("admin-1");
        when(access.allows("observation","ad-decision/7","view")).thenReturn(false);
        assertThrows(PublicHttpException.class,()->send("history",history));
        assertEquals(4,send("capabilities","{}").get("options").size());
    }

    @Test void closedSchemaAndRevocationBeforeResponse() {
        String body = command("ADS","[{\"scenarioRef\":\"single-cpc\"}]");
        for (String invalid : List.of(body+"{}",body.replace("single-cpc","positions-only"),
                body.replace("\"size\":3","\"size\":1.5"),body.replace("\"size\":3","\"size\":1,\"size\":2"),
                body.replace("\"size\":3","\"size\":3,\"source\":\"DIAGNOSTIC\"")))
            assertEquals(ErrorCode.BAD_REQUEST,assertThrows(PublicHttpException.class,()->send("compare",invalid)).errorCode());
        assertEquals(ErrorCode.CONFLICT,assertThrows(PublicHttpException.class,
                ()->send("compare",body.replace(revision,"old"))).errorCode());
        when(access.allows("observation","ad-decision/7","view")).thenReturn(true,false);
        assertEquals(ErrorCode.FORBIDDEN,assertThrows(PublicHttpException.class,()->send("compare",body)).errorCode());
        assertEquals(ErrorCode.FORBIDDEN,assertThrows(PublicHttpException.class,()->send("compare",
                body.replace(revision,send("capabilities","{}").get("revision").asText()))).errorCode());
    }

    @Test void historyBoundedAndExpiresAtFiveMinutes() throws Exception {
        var clock = mock(Clock.class);
        var history = new DiagnosticHistory(clock);
        var grant = new DiagnosticAccess(access,7,release,DiagnosticModel.ABSENT).current();
        var input = json.readTree(command("ADS","[{\"scenarioRef\":\"single-cpc\"}]"));
        try (var workers = new DiagnosticWorkers(2,1000)) {
            var first = DiagnosticComparisons.compare(grant,input,workers,DiagnosticModel.ABSENT);
            history.save(grant,first);
            for (int i=0;i<63;i++) history.save(grant,DiagnosticComparisons.compare(grant,input,workers,DiagnosticModel.ABSENT));
            assertNotNull(history.get(grant,first.batchId()));
            var last = DiagnosticComparisons.compare(grant,input,workers,DiagnosticModel.ABSENT);
            history.save(grant,last);
            assertThrows(PublicHttpException.class,()->history.get(grant,first.batchId()));
            when(clock.millis()).thenReturn(300_000L);
            assertThrows(PublicHttpException.class,()->history.get(grant,last.batchId()));
        }
    }
}
