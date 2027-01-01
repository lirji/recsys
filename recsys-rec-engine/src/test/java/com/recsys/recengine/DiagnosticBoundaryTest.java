package com.recsys.recengine;

import com.recsys.platform.web.PublicHttpException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DiagnosticBoundaryTest {
    @Test void diagnosticDependenciesAreLimitedToConfigurationAuthorizationAndClock() {
        var allowed = List.of(com.recsys.platform.security.ResourceAccess.class, long.class, String.class,
                java.time.Clock.class, int.class, DiagnosticModel.class);
        for (var type : List.of(DiagnosticDecisionController.class, DiagnosticAccess.class,
                DiagnosticHistory.class, DiagnosticSnapshotReader.class, DiagnosticComparisons.class)) {
            for (var constructor : type.getDeclaredConstructors())
                for (var dependency : constructor.getParameterTypes())
                    assertTrue(allowed.contains(dependency), type + " 意外引入 " + dependency);
        }
    }

    @Test void legacyRoutesCannotEnterBusinessServicesWhenIsolationIsRequired() throws Exception {
        var rec = mock(RecommendOrchestrator.class);
        var search = mock(SearchAdsOrchestrator.class);
        var feed = mock(FeedOrchestrator.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RecommendController(rec), new SearchAdsController(search, feed))
                .addInterceptors(new DiagnosticBoundary(true)).build();
        for (String path : List.of("recommend", "search", "search-ads", "feed"))
            mvc.perform(get("/api/" + path + "?q=test&userId=1&explain=true")).andExpect(status().isForbidden());
        verifyNoInteractions(rec,search,feed);
    }

    @Test void unsupportedPreviewParametersCannotSilentlyBecomeOrdinaryDeliveries() throws Exception {
        var rec = mock(RecommendOrchestrator.class);
        var search = mock(SearchAdsOrchestrator.class);
        var feed = mock(FeedOrchestrator.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RecommendController(rec), new SearchAdsController(search, feed))
                .addInterceptors(new DiagnosticBoundary(false)).build();
        for (String route : List.of("feed?explain=true","search-ads?q=test&rankStrategy=v1",
                "search?q=test&recallChannels=HOT","recommend?userId=1&explain=false&explain=true")) {
            mvc.perform(get("/api/" + route)).andExpect(status().isForbidden());
            mvc.perform(head("/api/" + route)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(rec,search,feed);
        mvc.perform(get("/api/recommend?userId=1&explain=true")).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control","no-store"));
        mvc.perform(get("/api/feed?explain=false&userId=1")).andExpect(status().isOk());
        verify(feed).feed(1L,null,0,null);
    }

    @Test void strictArrayAndByteLimitBeforeAnyServiceRead() {
        for (String raw : List.of("[1.0,2]", "[1,2] null", "[1,1]", "[1,9007199254740992]",
                "[1,\"2\"]", "[1,0]", "[1]", "[1,2]" + " ".repeat(4092))) {
            var request = rank(raw);
            assertThrows(PublicHttpException.class, () -> DiagnosticRequest.candidates(DiagnosticRequest.read(request,null)));
        }
        var valid = rank("[1,2]" + " ".repeat(4091));
        assertEquals(List.of(1L,2L),DiagnosticRequest.candidates(DiagnosticRequest.read(valid,null)));
        var forged = rank("[1,2]");
        forged.setQueryString("source=DIAGNOSTIC");
        assertThrows(PublicHttpException.class, () -> DiagnosticRequest.read(forged,null));
    }

    private MockHttpServletRequest rank(String body) {
        var request = new MockHttpServletRequest("POST","/api/debug/decisions");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
