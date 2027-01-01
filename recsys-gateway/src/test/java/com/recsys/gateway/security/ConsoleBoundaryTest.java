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
        client.get().uri("/api/advertiser/review-queue").exchange().expectStatus().is4xxClientError();
        for(String route:List.of("daily-report","operation-access","campaign-commands/a","campaigns","groups/4/ads","simulations",
                "simulation-commands/a","finance/entries","conversion-events"))
            client.get().uri("/api/advertiser/7/"+route).exchange().expectStatus().is4xxClientError();
        client.get().uri("/api/me/preferences").exchange().expectStatus().is4xxClientError();
    }

    @Test void formerPublicReadsRequireAuthentication() {
        var chain=new GatewaySecurityConfig().securityWebFilterChain(ServerHttpSecurity.http(),props,
                new EdgeCasdoorProperties(),mock(ReactiveJwtDecoder.class),new GatewaySecurityErrorHandler(errors));
        var client=WebTestClient.bindToWebHandler(x->x.getResponse().setComplete())
                .webFilter(new WebFilterChainProxy(chain)).build();
        for(String path:List.of("operations/tuning-history","operations/strategies","operations/search-rules/preview","alerts","diagnosis","items","items/7","user/1","report/index","report/file",
                "system/overview","system/modules","system/health","system/metrics","system/apis","system/commands","system/ops")) {
            client.get().uri("/api/console/"+path).exchange().expectStatus().isUnauthorized();
            client.post().uri("/api/console/"+path).exchange().expectStatus().isUnauthorized();
        }
        for(String path:List.of("incidents","traces/id","experience/summary","system/series",
                "report/experiment-context","items/extra","report/file/extra","jobs","job-plans","job-commands","readiness")) {
            client.get().uri("/api/console/"+path).exchange().expectStatus().isUnauthorized();
        }
        client.post().uri("/api/debug/decisions").exchange().expectStatus().isUnauthorized();
        client.post().uri("/api/console/experience/batches").exchange().expectStatus().isUnauthorized();
    }

    @Test void discoveryAndStaticProfilesKeepIdenticalRouteOwnership() throws Exception {
        var loader=new org.springframework.boot.env.YamlPropertySourceLoader();
        var normal=loader.load("discovery",new org.springframework.core.io.ClassPathResource("application.yml")).getFirst();
        var local=loader.load("static",new org.springframework.core.io.ClassPathResource("application-static.yml")).getFirst();
        var matcher=new org.springframework.util.AntPathMatcher();
        var routes=new java.util.LinkedHashMap<String,String>();
        for (int i=0;i<40;i++) {
            var base="spring.cloud.gateway.routes["+i+"].";
            Object id=normal.getProperty(base+"id");
            org.junit.jupiter.api.Assertions.assertEquals(id,local.getProperty(base+"id"));
            if (id==null) break;
            if ("personal-receipts".equals(id)) {
                org.junit.jupiter.api.Assertions.assertEquals("lb://recsys-behavior",normal.getProperty(base+"uri"));
                org.junit.jupiter.api.Assertions.assertEquals("http://localhost:${BEHAVIOR_PORT:8082}",local.getProperty(base+"uri"));
            }
            String pattern=(String)normal.getProperty(base+"predicates[0]");
            org.junit.jupiter.api.Assertions.assertEquals(pattern,local.getProperty(base+"predicates[0]"));
            for (String route:pattern.substring("Path=".length()).split(",")) routes.put(route,id.toString());
        }
        org.junit.jupiter.api.Assertions.assertEquals("rec-engine",routes.entrySet().stream()
                .filter(e->matcher.match(e.getKey(),"/api/console/operations/strategies/preview"))
                .findFirst().orElseThrow().getValue());
        // 两套配置均需精确放行预览，不能扩大到整个调试目录。
        org.junit.jupiter.api.Assertions.assertEquals("rec-engine",routes.get("/api/debug/preview"));
        org.junit.jupiter.api.Assertions.assertTrue(routes.keySet().stream()
                .noneMatch(pattern->matcher.match(pattern,"/api/debug/preview/extra")
                        || matcher.match(pattern,"/api/debug/other")));
        for(var kind:java.util.List.of("operations","receipts")) {
            var delivery="/api/delivery/v1/"+kind+"/"+java.util.UUID.randomUUID();
            var targets=routes.entrySet().stream().filter(e->matcher.match(e.getKey(),delivery))
                    .map(java.util.Map.Entry::getValue).toList();
            org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("rec-engine"),targets);
        }
        org.junit.jupiter.api.Assertions.assertTrue(routes.keySet().stream()
                .noneMatch(pattern->matcher.match(pattern,"/api/partners/v1/conversions/id")));
        // 开关命令与信号同属行为服务，不能被最后的 /api/me/** 通配规则抢走。
        var owners=java.util.Map.of("deliveries/id","rec-engine","preferences","rec-engine",
                "preference-commands/id","rec-engine","receipts/id","personal-receipts",
                "session-events/id","personal-receipts","sessions/id","personal-receipts");
        owners.forEach((key,expected)->{
            String owner=routes.entrySet().stream().filter(e->matcher.match(e.getKey(),"/api/me/"+key))
                    .findFirst().orElseThrow().getValue();
            org.junit.jupiter.api.Assertions.assertEquals(expected,owner,key);
        });
        for (String key:List.of("readiness","operations/tuning-history","jobs","job-commands/id")) {
            String owner=routes.entrySet().stream().filter(e->matcher.match(e.getKey(),"/api/console/"+key))
                    .findFirst().orElseThrow().getValue();
            org.junit.jupiter.api.Assertions.assertEquals(("readiness".equals(key)||key.equals("operations/tuning-history"))?"rec-engine":"console",owner);
        }
    }

    private WebTestClient catalog(boolean strict, boolean admission) {
        var filter=new CatalogProtocolFilter(strict,admission,props,errors);
        return WebTestClient.bindToWebHandler(x->filter.filter(x,e->e.getResponse().setComplete())).build();
    }

    @Test void campaignPathsCannotSubstituteCommandOrAdvertiser() {
        var open=catalog(true,true);
        String id=java.util.UUID.randomUUID().toString(),path="/api/advertiser/7/campaign-commands/"+id;
        var headers=new org.springframework.http.HttpHeaders();
        headers.set("X-Catalog-Command-Id",id);
        headers.set("X-Catalog-Advertiser-Id","7");
        open.put().uri(path).headers(h->h.addAll(headers)).exchange().expectStatus().isOk();
        for(String invalid:List.of(path+"?owner=7",path.replace("/7/","/8/"),path.replace(id,java.util.UUID.randomUUID().toString())))
            open.put().uri(invalid).headers(h->h.addAll(headers)).exchange().expectStatus().isBadRequest();
        open.put().uri(path).exchange().expectStatus().isBadRequest();
        catalog(false,false).put().uri(path).headers(h->h.addAll(headers)).exchange().expectStatus().isEqualTo(503);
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
            closed.method(method).uri(path).exchange().expectStatus().isBadRequest();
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

    @Test void diagnosticRejectsAmbiguousRequestsAndChunkedOverflowBeforeRouting() {
        var guard=new ConsoleWriteFilter(false,0,false,errors);
        var routed=new java.util.concurrent.atomic.AtomicInteger();
        var client=WebTestClient.bindToWebHandler(x->guard.filter(x,e->{
            routed.incrementAndGet();
            return e.getResponse().writeWith(e.getRequest().getBody());
        })).build();
        String preview="/api/debug/preview";
        var media=org.springframework.http.MediaType.APPLICATION_JSON;
        client.post().uri(preview+"?mode=recall").exchange().expectStatus().isBadRequest();
        client.post().uri(preview).contentType(media).exchange().expectStatus().isBadRequest();
        client.post().uri(preview).contentType(media).body(reactor.core.publisher.Flux.just(new byte[4096],new byte[1]),byte[].class)
                .exchange().expectStatus().isBadRequest();
        client.post().uri(preview).contentType(media).bodyValue("{}").exchange().expectStatus().isOk();
        org.junit.jupiter.api.Assertions.assertEquals(1,routed.getAndSet(0));
        String path="/api/debug/decisions";
        var json=org.springframework.http.MediaType.APPLICATION_JSON;
        for(String query:List.of("?userId=7","?mode=recall&mode=recall","?mode=unknown","?source=DIAGNOSTIC"))
            client.post().uri(path+query).contentType(json).bodyValue("[1,2]").exchange().expectStatus().isBadRequest();
        client.get().uri(path).exchange().expectStatus().isBadRequest();
        client.post().uri(path).contentType(json).header("Content-Encoding","gzip").bodyValue("[1,2]")
                .exchange().expectStatus().isBadRequest();
        client.post().uri(path).contentType(json).body(reactor.core.publisher.Flux.just(new byte[4096],new byte[1]),byte[].class)
                .exchange().expectStatus().isBadRequest();
        client.post().uri(path+"?mode=recall").bodyValue("x").exchange().expectStatus().isBadRequest();
        client.post().uri(path).contentType(json).exchange().expectStatus().isBadRequest();
        org.junit.jupiter.api.Assertions.assertEquals(0,routed.get());
        client.post().uri(path+"?mode=recall").exchange().expectStatus().isOk();
        client.post().uri(path).contentType(json).bodyValue("[1,2]").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control","no-store").expectBody(String.class).isEqualTo("[1,2]");
        org.junit.jupiter.api.Assertions.assertEquals(2,routed.get());
    }

    @Test void businessSearchAndCommandsUseExactMethodsAndBoundedBodies() {
        var filter=new ConsoleWriteFilter(false,0,false,errors);
        var client=WebTestClient.bindToWebHandler(x->filter.filter(x,e->e.getResponse().setComplete())).build();
        var json=org.springframework.http.MediaType.APPLICATION_JSON;
        for(String name:List.of("users/search","events/search","audit/search","catalog/import-checks")){
            var path="/api/console/"+name;
            client.post().uri(path).contentType(json).bodyValue("{}").exchange().expectStatus().isOk();
            client.post().uri(path+"?extra=1").contentType(json).bodyValue("{}").exchange().expectStatus().isBadRequest();
            client.post().uri(path).contentType(json).bodyValue("x".repeat(4097)).exchange().expectStatus().isEqualTo(413);
        }
        for(String prefix:List.of("/api/console/catalog/commands/","/api/user/7/interest-commands/")){
            String path=prefix+java.util.UUID.randomUUID();
            client.put().uri(path).contentType(json).bodyValue("{}").exchange().expectStatus().isOk();
            client.put().uri(path).contentType(json).header("Content-Encoding","gzip").bodyValue("{}").exchange().expectStatus().isBadRequest();
            client.post().uri(path).contentType(json).bodyValue("{}").exchange().expectStatus().isBadRequest();
        }
    }

    @Test void syntheticImagesHaveOneBoundedPathAndScope() {
        var off=new ConsoleWriteFilter(false,0,false,errors);
        var client=WebTestClient.bindToWebHandler(x->off.filter(x,e->e.getResponse().setComplete())).build();
        var path="/api/me/images/"+java.util.UUID.randomUUID();
        var png=org.springframework.http.MediaType.IMAGE_PNG;
        byte[] sample=new byte[8192];
        java.util.Arrays.fill(sample,(byte)3);
        client.put().uri(path).contentType(png).bodyValue(sample).exchange().expectStatus().isForbidden();
        var on=new ConsoleWriteFilter(false,0,true,errors);
        var forwarded=new java.util.concurrent.atomic.AtomicInteger();
        client=WebTestClient.bindToWebHandler(x->on.filter(x,e->
                org.springframework.core.io.buffer.DataBufferUtils.join(e.getRequest().getBody()).flatMap(data->{
                    try {
                        byte[] body=new byte[data.readableByteCount()];
                        data.read(body);
                        org.junit.jupiter.api.Assertions.assertArrayEquals(sample,body);
                        forwarded.incrementAndGet();
                        return e.getResponse().setComplete();
                    } finally { org.springframework.core.io.buffer.DataBufferUtils.release(data); }
                }))).build();
        client.put().uri(path).contentType(png).bodyValue(sample).exchange().expectStatus().isOk();
        client.put().uri(path).contentType(org.springframework.http.MediaType.IMAGE_JPEG)
                .bodyValue(sample).exchange().expectStatus().isOk();
        for(String blocked:List.of(path+"?url=excluded",path+"/extra","/api/me/images/x","/api/me/deliveries/1"))
            client.put().uri(blocked).contentType(png).bodyValue(sample).exchange().expectStatus().isBadRequest();
        for(String header:List.of("Content-Encoding","Content-Disposition"))
            client.put().uri(path).contentType(png).header(header,"bad").bodyValue(sample).exchange().expectStatus().isBadRequest();
        client.put().uri(path).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
        client.put().uri(path).contentType(png).bodyValue(new byte[192*1024+1]).exchange().expectStatus().isBadRequest();
        client.put().uri(path).contentType(png).body(reactor.core.publisher.Flux.just(new byte[150000],new byte[50000]),
                byte[].class).exchange().expectStatus().isBadRequest();
        client.post().uri("/api/me/suggestions").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue(sample).exchange().expectStatus().isBadRequest();
        org.junit.jupiter.api.Assertions.assertEquals(2,forwarded.get());
    }

    @Test void versionSwitchAndExperienceGate() {
        var filter=new ConsoleWriteFilter(true,2,false,errors);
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
