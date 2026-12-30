package com.recsys.recengine;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.platform.security.MethodSecurityConfig;
import com.recsys.rank.RuleRankService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DebugDecisionControllerTest {
    private final com.recsys.platform.security.ResourceAccess access = mock(com.recsys.platform.security.ResourceAccess.class);
    private final FeatureService features = mock(FeatureService.class);
    private final ContentService content = mock(ContentService.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(DebugDecisionController.class, MethodSecurityConfig.class)
            .withBean(com.recsys.platform.security.ResourceAccess.class, () -> access)
            .withBean(FeatureService.class, () -> features)
            .withBean(ContentService.class, () -> content)
            .withBean(RuleRankService.class, () -> mock(RuleRankService.class))
            .withPropertyValues("recsys.debug.decisions.test-user=7",
                    "recsys.feature.release=demo:01234567-1234-1234-1234-123456789012");

    @Test void absentByDefaultAndWithoutExplicitSecurity() {
        runner.run(c -> assertThat(c).doesNotHaveBean(DebugDecisionController.class));
        var enabled = runner.withPropertyValues("recsys.debug.decisions.enabled=true");
        enabled.run(c -> assertThat(c).doesNotHaveBean(DebugDecisionController.class));
        enabled.withPropertyValues("recsys.security.enabled=false")
                .run(c -> assertThat(c).doesNotHaveBean(DebugDecisionController.class));
    }

    @Test void nonAdminCannotReadEvenWithBothFlagsAndAdminUsesOnlyPinnedSubject() {
        runner.withPropertyValues("recsys.debug.decisions.enabled=true", "recsys.security.enabled=true")
                .run(c -> {
                    var controller = c.getBean(DebugDecisionController.class);
                    var ids = List.of(1L, 2L);
                    try {
                        login("ROLE_ADVERTISER");
                        assertThrows(AccessDeniedException.class, () -> controller.compare(ids));
                        verifyNoInteractions(features, content);
                        login("ROLE_ADMIN");
                        when(access.scope()).thenReturn("other", "demo");
                        assertThrows(com.recsys.platform.web.PublicHttpException.class, () -> controller.compare(ids));
                        verifyNoInteractions(features, content);
                        assertThat(controller.compare(ids).reason()).isEqualTo("missing_inputs");
                        verify(features).userFeatures(7L);
                        verify(features).itemFeatures(ids);
                        verify(content).findByIds(ids);
                        verify(access,times(2)).require("observation", "rank-decision/7", "view");
                        doThrow(new com.recsys.platform.web.PublicHttpException(com.recsys.common.error.ErrorCode.FORBIDDEN))
                                .when(access).require("observation", "rank-decision/7", "view");
                        assertThrows(com.recsys.platform.web.PublicHttpException.class, () -> controller.compare(ids));
                        verifyNoMoreInteractions(features, content);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
    }

    @Test void revokedDuringCalculationCannotReceivePartialResult() {
        runner.withPropertyValues("recsys.debug.decisions.enabled=true", "recsys.security.enabled=true")
                .run(c -> {
                    try {
                        login("ROLE_ADMIN");
                        when(access.scope()).thenReturn("demo");
                        doNothing().doThrow(new com.recsys.platform.web.PublicHttpException(
                                com.recsys.common.error.ErrorCode.FORBIDDEN))
                                .when(access).require("observation", "rank-decision/7", "view");
                        var controller = c.getBean(DebugDecisionController.class);
                        assertThrows(com.recsys.platform.web.PublicHttpException.class,
                                () -> controller.compare(List.of(1L, 2L)));
                        verify(features).userFeatures(7L);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
    }

    private static void login(String role) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("test", null, List.of(new SimpleGrantedAuthority(role))));
    }
}
