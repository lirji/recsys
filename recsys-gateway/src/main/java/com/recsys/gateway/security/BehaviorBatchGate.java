package com.recsys.gateway.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.gateway.web.GatewayErrorResponses;
import com.recsys.platform.security.AuthProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/** 仅对有号批量协议生效。主体和业务资源的绑定由行为服务按受信令牌复核。 */
@Configuration(proxyBeanMethods = false)
public class BehaviorBatchGate implements GlobalFilter, Ordered {
    private final GatewayErrorResponses responses;

    public BehaviorBatchGate(GatewayErrorResponses responses) {
        this.responses = responses;
    }

    static final String PREFIX = "/api/behavior/v2/**";
    public static final String BATCH = "/api/behavior/v2/batch";
    private static final int MAX_BYTES = 1024 * 1024;

    /** 关闭时在认证之前统一隐藏。启用也不允许无认证模式或演示密钥接入。 */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    WebFilter behaviorAdmission(@Value("${recsys.behavior.v2.enabled:false}") boolean enabled,
                                AuthProperties auth, EdgeCasdoorProperties casdoor) {
        var namespace = PathPatternParser.defaultInstance.parse(PREFIX);
        var defaults = new AuthProperties();
        return (exchange, chain) -> {
            var request = exchange.getRequest();
            if (!namespace.matches(request.getPath().pathWithinApplication())) return chain.filter(exchange);
            if (!enabled || request.getMethod() != HttpMethod.POST || !BATCH.equals(request.getURI().getRawPath())) {
                return responses.writeError(exchange, ErrorCode.NOT_FOUND);
            }
            boolean unsafeInternal = auth.getInternalSecret().isBlank()
                    || defaults.getInternalSecret().equals(auth.getInternalSecret());
            boolean unsafeLegacy = !casdoor.isEnabled() && (auth.getEdgeSecret().isBlank()
                    || defaults.getEdgeSecret().equals(auth.getEdgeSecret()));
            if (!auth.isEnabled() || unsafeInternal || unsafeLegacy) {
                return responses.writeError(exchange, ErrorCode.SERVICE_UNAVAILABLE);
            }
            return chain.filter(exchange);
        };
    }

    @Override public int getOrder() { return 100; }

    /** 先执行安全链和可选 Redis 限流，再有界读取。拒绝查询身份和压缩正文。 */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var request = exchange.getRequest();
        if (!BATCH.equals(request.getURI().getRawPath())) return chain.filter(exchange);
        if (request.getURI().getRawQuery() != null || request.getHeaders().containsKey(HttpHeaders.CONTENT_ENCODING)) {
            return responses.writeError(exchange, ErrorCode.BAD_REQUEST);
        }
        return ConsoleWriteFilter.bounded(exchange, chain, MAX_BYTES, false, false, responses, ErrorCode.PAYLOAD_TOO_LARGE);
    }
}
