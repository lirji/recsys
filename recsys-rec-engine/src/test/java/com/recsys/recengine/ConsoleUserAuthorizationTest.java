package com.recsys.recengine;

import com.recsys.platform.security.ResourceAccess;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 走真实方法安全代理，确认角色、对象、策略覆盖三道检查在执行推荐之前生效。 */
class ConsoleUserAuthorizationTest {
    @EnableMethodSecurity
    static class Security {}

    @Test void onlyExplicitlyGrantedUserAndActionReachEngine() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var access = mock(ResourceAccess.class);
            var engine = mock(RecommendOrchestrator.class);
            context.register(Security.class, RecommendController.class);
            context.registerBean("resourceAccess", ResourceAccess.class, () -> access);
            context.registerBean(RecommendOrchestrator.class, () -> engine);
            context.refresh();
            // 排除容器触发的生命周期钩子，仅核对来自请求的调用。
            clearInvocations(engine);
            var api = context.getBean(RecommendController.class);
            when(access.userAction(7, "diagnose")).thenReturn(true);
            authenticate("USER");
            assertThatThrownBy(() -> api.search("q", 7, 1, true)).isInstanceOf(AccessDeniedException.class);
            verifyNoInteractions(access);
            authenticate("ADMIN");
            assertThatThrownBy(() -> api.search("q", 8, 1, true)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> api.recommend(7, 1, "feed", null, true, "base", null, null))
                    .isInstanceOf(AccessDeniedException.class);
            verify(access).userAction(7, "override");
            verifyNoInteractions(engine);
            api.recommend(7, 1, "feed", null, true, null, null, null);
            verify(engine).recommend(any(), eq(true), any());
            when(access.userAction(7, "diagnose")).thenReturn(false);
            assertThatThrownBy(() -> api.search("q", 7, 1, true)).isInstanceOf(AccessDeniedException.class);
            verifyNoMoreInteractions(engine);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static void authenticate(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "operator", null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }
}
