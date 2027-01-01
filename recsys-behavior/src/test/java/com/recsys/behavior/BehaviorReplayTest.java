package com.recsys.behavior;

import com.recsys.platform.security.AuthProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.recsys.behavior.events.ControlledBehavior.Result.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 精确计数进入受理事务的次数，防止仅断言幂等行数时漏掉重复查询。 */
class BehaviorReplayTest {
    private static final String RATING = """
            {"clientEventId":"a","userId":7,"itemId":42,"action":"RATING","value":1}
            """;
    private final BehaviorService service = mock(BehaviorService.class);
    private BehaviorBatchController controller;

    @BeforeEach void setup() {
        var security = new AuthProperties();
        security.setInternalSecret(UUID.randomUUID().toString());
        var auth = new UsernamePasswordAuthenticationToken("reporter", null,
                AuthorityUtils.createAuthorityList("ROLE_BEHAVIOR_REPORT"));
        auth.setDetails("edge");
        SecurityContextHolder.getContext().setAuthentication(auth);
        var grants = Map.of("reporter", new BehaviorBatchController.Permission(7, Set.of(42L)));
        controller = new BehaviorBatchController(service, security, new BehaviorBatchController.Settings(true, grants), "lab");
        when(service.controlledAvailable()).thenReturn(true);
    }

    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    private List<BehaviorBatchController.Item> submit(List<String> events) {
        var req = new MockHttpServletRequest();
        req.setContent(("[" + String.join(",", events) + "]").getBytes(StandardCharsets.UTF_8));
        return controller.report(req).getBody().data().results();
    }

    @Test void thousandIdenticalRowsUseOneConfirmationPerRequest() {
        when(service.recordControlled(any(), any())).thenReturn(ACCEPTED, DUPLICATE);
        var batch = Collections.nCopies(1000, RATING);
        for (int round = 1; round <= 2; round++) {
            var rows = submit(batch);
            assertEquals(1000, rows.size());
            verify(service, times(round)).recordControlled(any(), any());
            for (int i = 0; i < rows.size(); i++) {
                boolean first = round == 1 && i == 0;
                assertEquals(new BehaviorBatchController.Item(i, "a", first ? "ACCEPTED" : "DUPLICATE",
                        first ? "COMMITTED" : "ALREADY_COMMITTED"), rows.get(i));
            }
        }
    }

    @Test void onlyConfirmedExactEntriesCanBeReused() {
        when(service.recordControlled(any(), any())).thenThrow(new IllegalStateException())
                .thenReturn(REJECTED, ACCEPTED, CONFLICT, CONFLICT, DUPLICATE);
        String changed = RATING.replace(":1}", ":2}");
        String bucket = RATING.replace(":1}", ":1,\"bucket\":\"other\"}");
        var rows = submit(List.of(RATING, RATING, RATING, changed, changed, bucket, RATING));
        assertEquals(List.of("UNKNOWN", "REJECTED", "ACCEPTED", "CONFLICT", "CONFLICT", "DUPLICATE", "DUPLICATE"),
                rows.stream().map(BehaviorBatchController.Item::status).toList());
        verify(service, times(6)).recordControlled(any(), any());
    }
}
