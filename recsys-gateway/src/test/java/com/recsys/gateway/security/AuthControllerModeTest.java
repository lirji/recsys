package com.recsys.gateway.security;

import com.recsys.platform.security.AuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** 统一登录时移除本地签发入口，保留独立部署原有的登录方式。 */
class AuthControllerModeTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(AuthProperties.class)
            .withUserConfiguration(AuthController.class);

    @Test
    void casdoorDoesNotRegisterLocalLogin() {
        context.withPropertyValues("recsys.security.casdoor.enabled=true")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(AuthController.class));
    }

    @Test
    void legacyLoginRemainsAvailableWhenCasdoorIsOff() {
        context.run(ctx -> assertThat(ctx).hasSingleBean(AuthController.class));
        context.withPropertyValues("recsys.security.casdoor.enabled=false")
                .run(ctx -> assertThat(ctx).hasSingleBean(AuthController.class));
    }
}
