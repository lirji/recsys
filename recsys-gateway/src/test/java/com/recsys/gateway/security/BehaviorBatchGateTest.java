package com.recsys.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.gateway.RateLimitConfig;
import com.recsys.gateway.web.GatewayErrorResponses;
import com.recsys.platform.security.AuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.recsys.gateway.security.BehaviorBatchGate.BATCH;
import static org.junit.jupiter.api.Assertions.*;

/** 保护旧版授权和新版默认关闭边界。真实路由转发在隔离网关复核。 */
class BehaviorBatchGateTest {
    private final GatewayErrorResponses errors = new GatewayErrorResponses(new ObjectMapper());
    private final BehaviorBatchGate gate = new BehaviorBatchGate(errors);
    private final AuthProperties auth = new AuthProperties();

    private WebTestClient client(boolean enabled) {
        var casdoor = new EdgeCasdoorProperties();
        var chain = new GatewaySecurityConfig().securityWebFilterChain(ServerHttpSecurity.http(), auth, casdoor,
                role -> Mono.just(Jwt.withTokenValue(role).header("alg", "HS256").subject("reporter")
                        .claim("roles", List.of(role)).build()), new GatewaySecurityErrorHandler(errors));
        return WebTestClient.bindToWebHandler(exchange -> exchange.getResponse().setComplete())
                .webFilter(gate.behaviorAdmission(enabled, auth, casdoor), new WebFilterChainProxy(chain)).build();
    }

    @Test void closedUnsafeOrDisabledCannotForward() {
        client(false).post().uri(BATCH).exchange().expectStatus().isNotFound();
        client(true).post().uri(BATCH).exchange().expectStatus().isEqualTo(503);
        auth.setInternalSecret(UUID.randomUUID().toString());
        client(true).post().uri(BATCH).exchange().expectStatus().isEqualTo(503);
        auth.setEdgeSecret(UUID.randomUUID().toString());
        auth.setEnabled(false);
        client(true).post().uri(BATCH).exchange().expectStatus().isEqualTo(503);
    }

    @Test void dedicatedRoleOnlyForExactPostWhileLegacyRequiresAdmin() {
        auth.setEdgeSecret(UUID.randomUUID().toString());
        auth.setInternalSecret(UUID.randomUUID().toString());
        var http = client(true);
        http.post().uri(BATCH).exchange().expectStatus().isUnauthorized();
        http.post().uri(BATCH).headers(h -> h.setBearerAuth("ADMIN")).exchange().expectStatus().isForbidden();
        http.post().uri(BATCH).headers(h -> h.setBearerAuth("BEHAVIOR_REPORT")).exchange().expectStatus().isOk();
        http.get().uri(BATCH).exchange().expectStatus().isNotFound();
        for (String path : List.of("/api/behavior/v2", BATCH + "/", BATCH + ";extra")) {
            http.post().uri(path).headers(h -> h.setBearerAuth("BEHAVIOR_REPORT")).exchange().expectStatus().isNotFound();
        }
        for (String path : List.of("/api/behavior", "/api/behavior/batch")) {
            http.post().uri(path).exchange().expectStatus().isUnauthorized();
            http.post().uri(path).headers(h -> h.setBearerAuth("USER")).exchange().expectStatus().isForbidden();
            http.post().uri(path).headers(h -> h.setBearerAuth("ADMIN")).exchange().expectStatus().isOk();
        }
    }

    @Test void rateKeyUsesTrustedPrincipalOnlyForVersionedBatch() {
        var key = new RateLimitConfig().userKeyResolver();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(BATCH + "?userId=7"))
                .mutate().principal(Mono.just((Principal) () -> "reporter")).build();
        assertEquals("reporter:reporter", key.resolve(exchange).block());
        assertEquals("u:7", key.resolve(MockServerWebExchange.from(MockServerHttpRequest.post("/api/behavior?userId=7"))).block());
    }

    @Test void chunkedLimitNeverForwardsPartialBytes() {
        var buffers = DefaultDataBufferFactory.sharedInstance;
        var forwarded = new AtomicInteger();
        for (int extra : List.of(0, 1)) {
            var request = MockServerHttpRequest.post(BATCH).body(Flux.just(
                    buffers.wrap(new byte[524288]), buffers.wrap(new byte[524288 + extra])));
            var exchange = MockServerWebExchange.from(request);
            gate.filter(exchange, next -> next.getRequest().getBody().doOnNext(body -> {
                assertEquals(1048576, body.readableByteCount());
                forwarded.incrementAndGet();
            }).then()).block();
            if (extra > 0) {
                assertEquals(413, exchange.getResponse().getStatusCode().value());
                assertTrue(exchange.getResponse().getBodyAsString().block().contains("PAYLOAD_TOO_LARGE"));
            }
        }
        assertEquals(1, forwarded.get());
    }

    @Test void onlyNewBatchGetsDedicatedTimeoutBeforeWildcard() {
        for (String name : List.of("application.yml", "application-static.yml")) {
            var yaml = new YamlPropertiesFactoryBean();
            yaml.setResources(new ClassPathResource(name));
            var props = yaml.getObject();
            int batch = -1, legacy = -1;
            for (int i = 0; i < 20; i++) {
                var route = "spring.cloud.gateway.routes[" + i + "]";
                if ("behavior-v2-batch".equals(props.getProperty(route + ".id"))) {
                    batch = i;
                    assertEquals("Path=" + BATCH, props.getProperty(route + ".predicates[0]"));
                    assertEquals("Method=POST", props.getProperty(route + ".predicates[1]"));
                    assertTrue(props.getProperty(route + ".uri").contains(name.contains("static") ? "BEHAVIOR_PORT" : "recsys-behavior"));
                    assertNotNull(props.getProperty(route + ".metadata.response-timeout"));
                    assertNull(props.getProperty(route + ".filters[0]"));
                }
                if ("behavior".equals(props.getProperty(route + ".id"))) legacy = i;
            }
            assertTrue(batch >= 0 && legacy > batch);
        }
    }
}
