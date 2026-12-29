package com.recsys.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.gateway.web.GatewayErrorResponses;
import com.recsys.platform.security.AuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import static org.mockito.Mockito.mock;

/** 在真实安全链前模拟上下游，验证公开路径边界和目录准入。 */
class ConsoleBoundaryTest {
    private final GatewayErrorResponses errors=new GatewayErrorResponses(new ObjectMapper());
    private final AuthProperties props=new AuthProperties();

    @Test void diagnosticNeverOpensWhenAuthenticationIsDisabled() {
        props.setEnabled(false);
        var chain = new GatewaySecurityConfig().securityWebFilterChain(ServerHttpSecurity.http(), props,
                new EdgeCasdoorProperties(), mock(ReactiveJwtDecoder.class), new GatewaySecurityErrorHandler(errors));
        var client = WebTestClient.bindToWebHandler(x -> x.getResponse().setComplete())
                .webFilter(new WebFilterChainProxy(chain)).build();
        client.post().uri("/api/debug/decisions").exchange().expectStatus().is4xxClientError();
    }

    @Test void publicReadsAreExact() {
        var chain=new GatewaySecurityConfig().securityWebFilterChain(ServerHttpSecurity.http(),props,
                new EdgeCasdoorProperties(),mock(ReactiveJwtDecoder.class),new GatewaySecurityErrorHandler(errors));
        var client=WebTestClient.bindToWebHandler(x->x.getResponse().setComplete())
                .webFilter(new WebFilterChainProxy(chain)).build();
        for(String path:List.of("alerts","diagnosis","items","items/7","user/1","report/index","report/file",
                "system/overview","system/modules","system/health","system/metrics","system/apis","system/commands","system/ops")) {
            client.get().uri("/api/console/"+path).exchange().expectStatus().isOk();
            client.post().uri("/api/console/"+path).exchange().expectStatus().isUnauthorized();
        }
        for(String path:List.of("incidents","traces/id","experience/summary","system/series",
                "report/experiment-context","items/extra","report/file/extra")) {
            client.get().uri("/api/console/"+path).exchange().expectStatus().isUnauthorized();
        }
        client.post().uri("/api/debug/decisions").exchange().expectStatus().isUnauthorized();
        client.post().uri("/api/console/experience/batches").exchange().expectStatus().isUnauthorized();
    }

    private WebTestClient catalog(boolean strict, boolean admission) {
        var filter=new CatalogProtocolFilter(strict,admission,props,errors);
        return WebTestClient.bindToWebHandler(x->filter.filter(x,e->e.getResponse().setComplete())).build();
    }

    @Test void guardBeforeRouting() {
        var open=catalog(true,true);
        var closed=catalog(false,false);
        String cmd="X-Catalog-Command-Id", owner="X-Catalog-Advertiser-Id", id=java.util.UUID.randomUUID().toString();
        for(String spec:List.of("POST /api/advertiser","PUT /api/advertiser/7","POST /api/advertiser/7/ad",
                "PUT /api/advertiser/ad/4","PUT /api/advertiser/ad/4/status","POST /api/advertiser/ad/4/review",
                "POST /api/advertiser/ad/4/submit-review","DELETE /api/advertiser/ad/4",
                "POST /api/advertiser/ad/4/creative","PUT /api/advertiser/creative/5","DELETE /api/advertiser/creative/5",
                "POST /api/advertiser/ad/4/bidword","PUT /api/advertiser/bidword/2","DELETE /api/advertiser/bidword/2")) {
            var method=HttpMethod.valueOf(spec.split(" ")[0]);
            String path=spec.split(" ")[1];
            closed.method(method).uri(path).exchange().expectStatus().isOk();
            open.method(method).uri(path).exchange().expectStatus().isBadRequest();
            var headers=new org.springframework.http.HttpHeaders();
            headers.set(cmd,id);
            if(!path.equals("/api/advertiser")) headers.set(owner,"7");
            open.method(method).uri(path).headers(h->h.addAll(headers)).exchange().expectStatus().isOk();
            closed.method(method).uri(path).headers(h->h.addAll(headers)).exchange().expectStatus().isEqualTo(503);
            headers.add(cmd,id);
            open.method(method).uri(path).headers(h->h.addAll(headers)).exchange().expectStatus().isBadRequest();
        }
        open.post().uri("/api/experiment/commands").header(cmd,id).exchange().expectStatus().isBadRequest();
        catalog(true,false).post().uri("/api/advertiser").header(cmd,id).exchange().expectStatus().isEqualTo(503);
    }

    @Test void versionSwitchAndExperienceGate() {
        var filter=new ConsoleWriteFilter(true,2,errors);
        var client=WebTestClient.bindToWebHandler(x->filter.filter(x,e->
                e.getResponse().writeWith(e.getRequest().getBody()))).build();
        client.post().uri("/api/experiment/enabled").exchange().expectStatus().isEqualTo(409);
        client.delete().uri("/api/experiment/override").exchange().expectStatus().isEqualTo(409);
        client.post().uri("/api/experiment/commands").bodyValue("same")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("same");
        var path="/api/console/experience/batches";
        client.post().uri(path).contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue("x".repeat(32769)).exchange().expectStatus().isBadRequest();
        client.post().uri(path).contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue("ok").exchange().expectStatus().isOk();
        client.post().uri(path).contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue("limited").exchange().expectStatus().isEqualTo(429);
    }
}
