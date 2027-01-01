package com.recsys.platform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.ApiError;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 共享 MVC 和 Security 依赖的离线作业也需要注入鉴权配置，但没有 MVC 路由。
 * 仅 Servlet 服务启用 Web 安全链，避免报表作业创建依赖 MVC 的路径匹配器。
 *
 * <p>Servlet 安全链<b>始终注册</b>:{@code recsys.security.enabled=true} 时无状态认证 + permit-paths 放行 + 内部令牌解析;
 * {@code false}(nosec)时退化为 permit-all——这样关闭安全不会触发 Spring Boot 默认安全把服务锁死。
 * 方法级授权由独立的 {@link MethodSecurityConfig} 按同一开关控制。
 */
@Configuration
@Import(InternalSecurityConfig.ServletSecurity.class)
@EnableConfigurationProperties(AuthProperties.class)
@ConditionalOnClass(name = {
        "org.springframework.web.servlet.DispatcherServlet",
        "org.springframework.security.web.SecurityFilterChain"})
public class InternalSecurityConfig {

    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @EnableWebSecurity
    static class ServletSecurity {

        @Bean
        public SecurityFilterChain recsysSecurityFilterChain(HttpSecurity http, AuthProperties props,
                                                            ObjectMapper objectMapper, org.springframework.core.env.Environment env) throws Exception {
            http.csrf(csrf -> csrf.disable())
                    .cors(cors -> {
                    })
                    .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

            if (!props.isEnabled()) {
                // nosec:显式 permit-all,覆盖 Spring Boot 默认安全,避免关闭安全反被锁死。
                http.authorizeHttpRequests(reg -> reg.anyRequest().permitAll());
                return http.build();
            }

            String[] permit = props.getPermitPaths().toArray(new String[0]);
            http.authorizeHttpRequests(reg -> {
                        if ("recsys-console".equals(env.getProperty("spring.application.name"))) {
                            reg.requestMatchers(org.springframework.http.HttpMethod.GET, ConsoleRoutes.publicReads()).permitAll();
                        }
                        reg
                            // 优先于外部配置，避免旧 Nacos 的通配路径重新公开敏感数据。
                            .requestMatchers("/api/console/**").hasRole("ADMIN")
                            .requestMatchers(permit).permitAll()
                            .anyRequest().authenticated();
                    })
                    .addFilterBefore(new InternalTokenAuthFilter(props), UsernamePasswordAuthenticationFilter.class)
                    .exceptionHandling(ex -> ex
                            .authenticationEntryPoint((req, res, e) ->
                                    writeError(res, ErrorCode.UNAUTHENTICATED, req.getRequestURI(), objectMapper))
                            .accessDeniedHandler((req, res, e) ->
                                    writeError(res, ErrorCode.FORBIDDEN, req.getRequestURI(), objectMapper)));
            return http.build();
        }
    }

    /** 复用服务序列化配置，确保trace/path中的控制字符也被正确转义，响应结构与Controller一致。 */
    private static void writeError(HttpServletResponse res, ErrorCode error, String path, ObjectMapper objectMapper)
            throws IOException {
        res.setStatus(error.httpStatus());
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
        res.getWriter().write(objectMapper.writeValueAsString(ApiError.of(error, path, null)));
    }
}
