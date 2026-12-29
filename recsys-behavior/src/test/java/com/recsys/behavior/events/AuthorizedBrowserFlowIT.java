package com.recsys.behavior.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.personal.*;
import com.recsys.common.personal.*;
import com.recsys.platform.security.*;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.recsys.recengine.personal.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.*;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.junit.jupiter.Container;

import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** 配合 scripts/test-authorized-flow.py 实际登录。两套 HTTP 上下文均验签，浏览器无法自行声明用户。 */
@EnabledIfSystemProperty(named="recsys.personal.browser",matches="true")
@Testcontainers
class AuthorizedBrowserFlowIT {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final BehaviorEventsKafkaTest.KafkaFixture KAFKA=new BehaviorEventsKafkaTest.KafkaFixture();
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final AuthProperties auth=new AuthProperties();
    static AuthorizedEngineFixture engine;
    static VerifiedReceiptService receipts;
    static String scope;

    @Test void checkBoundariesAfterRealBrowser() throws Exception {
        var dir=Path.of(System.getenv("RX_DIR"));
        scope=System.getenv("RECSYS_INTEGRATION_SCOPE");
        auth.setInternalSecret(System.getenv("RECSYS_INTERNAL_SECRET"));
        var person=PersonalIdentity.fromClaims(scope,System.getenv("CASDOOR_ISSUER"),System.getenv("CASDOOR_ORG"),
                System.getenv("RX_SUBJECT"),System.getenv("RECSYS_PERSONAL_CLIENT_ID"),null);
        var fixture=new VerifiedReceiptPostgresTest();
        fixture.setup(PG);
        var connection=new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                REDIS.getHost(),REDIS.getMappedPort(6379));
        try {
            connection.afterPropertiesSet();
            engine=AuthorizedEngineFixture.prepare(PG,person,connection,dir);
            runBrowser(dir,person,fixture);
        } finally {
            connection.destroy();
        }
        assertEquals(2,fixture.count("exposure"));
        assertEquals(3,fixture.count("fact"));
        assertEquals(4,fixture.count("command"));
        assertEquals(2,fixture.count("outbox"));
        assertEquals(2,fixture.f.jdbc.queryForObject("""
                SELECT count(DISTINCT e.exposure_id) FROM personal_receipt_v1.exposure e
                JOIN personal_receipt_v1.outbox o ON o.scope=e.scope AND o.aggregate_id=e.exposure_id AND o.kind='VISIBLE'
                WHERE o.scope=? AND o.traffic='ISOLATED'
                """,Integer.class,scope));
        checkAttribution(dir,person,fixture);
        PersonalChainIntegrationTest.verify(PG,KAFKA,REDIS,fixture.f,scope,7,42,2);
        Files.createFile(dir.resolve("verified"));
    }

    private void runBrowser(Path dir,PersonalIdentity person,VerifiedReceiptPostgresTest fixture) throws Exception {
        try(var issuing=start(Issuing.class)) {
            int port=issuing.getWebServer().getPort();
            var client=new EngineProofClient(auth,URI.create("http://127.0.0.1:"+port));
            receipts=new VerifiedReceiptService(client,fixture.f.repo,fixture.f.sessions,true,true,false);
            try(var accepting=start(Accepting.class)) {
                Files.writeString(dir.resolve("ports.tmp"),new ObjectMapper().writeValueAsString(
                        Map.of("engine",port,"behavior",accepting.getWebServer().getPort())));
                Files.move(dir.resolve("ports.tmp"),dir.resolve("ports.json"),StandardCopyOption.ATOMIC_MOVE);
                await(dir,"revoke");
                assertEquals(1,fixture.f.jdbc.update("""
                    UPDATE preferences_v1.preference_head SET enabled=false WHERE scope=? AND subject=? AND source=?
                    """,scope,person.subject(),person.source()));
                Files.createFile(dir.resolve("revoked"));
                await(dir,"done");
            }
        }
    }

    private void checkAttribution(Path dir,PersonalIdentity person,VerifiedReceiptPostgresTest fixture) throws Exception {
        // 跨服务只在独占库中核账，确保回执确实属于本次登录、交付、曝光和内容。
        assertEquals(1,fixture.f.jdbc.queryForObject("""
                SELECT count(*) FROM personal_receipt_v1.exposure a
                JOIN personal_delivery_v1.delivery d USING(scope,subject,source,user_id,operation_id,delivery_id)
                JOIN personal_delivery_v1.delivery_snapshot b USING(scope,delivery_id,exposure_id,receipt_ref,item_id,position)
                WHERE a.scope=? AND a.subject=? AND a.source=? AND a.user_id=7 AND a.item_id=42 AND d.scene='FEED'
                """,Integer.class,scope,person.subject(),person.source()));
        var ids=new ObjectMapper().readTree(dir.resolve("ids.json").toFile());
        assertEquals(1,fixture.f.jdbc.queryForObject("""
                SELECT count(*) FROM personal_receipt_v1.exposure a
                JOIN personal_receipt_v1.fact v USING(scope,exposure_id)
                JOIN personal_receipt_v1.fact c USING(scope,exposure_id)
                JOIN user_behavior b ON b.id=c.behavior_id AND b.user_id=a.user_id AND b.item_id=a.item_id
                JOIN behavior_event_outbox o ON o.event_id=c.event_id
                WHERE a.operation_id=?::uuid AND a.delivery_id=?::uuid AND a.exposure_id=?::uuid
                  AND v.kind='VISIBLE' AND v.receipt_id=?::uuid AND v.accepted_ms IS NOT NULL
                  AND c.kind='CLICK' AND c.receipt_id=?::uuid AND c.accepted_ms IS NOT NULL
                """,Integer.class,ids.required("operation").asText(),ids.required("delivery").asText(),
                ids.required("exposure").asText(),ids.required("visible").asText(),ids.required("click").asText()));
        // 同一内容在搜索与推荐中分别记一次可见，只对实际展开的推荐计点击。
        assertEquals(1,fixture.f.jdbc.queryForObject("""
                SELECT count(*) FROM personal_receipt_v1.exposure a
                JOIN personal_delivery_v1.delivery d USING(scope,subject,source,user_id,operation_id,delivery_id)
                JOIN personal_delivery_v1.delivery_snapshot b USING(scope,delivery_id,exposure_id,receipt_ref,item_id,position)
                JOIN personal_delivery_v1.search_attempt s USING(delivery_id)
                JOIN personal_delivery_v1.search_rank r USING(scope,delivery_id,item_id)
                JOIN personal_receipt_v1.fact v USING(scope,exposure_id)
                WHERE a.scope=? AND a.subject=? AND a.source=? AND a.user_id=7 AND a.item_id=42 AND d.scene='SEARCH'
                  AND s.lexical='OK' AND s.image='OK' AND r.lexical_rank=1 AND r.visual_rank=1
                  AND a.operation_id=?::uuid AND a.delivery_id=?::uuid AND a.exposure_id=?::uuid
                  AND v.kind='VISIBLE' AND v.receipt_id=?::uuid AND v.accepted_ms IS NOT NULL
                """,Integer.class,scope,person.subject(),person.source(),ids.required("searchOperation").asText(),
                ids.required("searchDelivery").asText(),ids.required("searchExposure").asText(),ids.required("searchVisible").asText()));
    }

    private static void await(Path dir,String stage) throws Exception {
        long deadline=System.nanoTime()+Duration.ofMinutes(4).toNanos();
        while(!Files.exists(dir.resolve(stage))) {
            assertFalse(Files.exists(dir.resolve("failed")),"浏览器验收提前终止");
            assertTrue(System.nanoTime()<deadline,"等待浏览器验收超时");
            Thread.sleep(150);
        }
    }

    private static ServletWebServerApplicationContext start(Class<?> config) {
        return (ServletWebServerApplicationContext)new SpringApplication(config).run(
                "--spring.config.location=optional:classpath:/browser-fixture-missing.yml",
                "--spring.cloud.nacos.config.import-check.enabled=false","--server.address=127.0.0.1","--server.port=0",
                "--server.tomcat.threads.max=8","--recsys.personal.enabled=true",
                "--recsys.personal.search.enabled=true","--recsys.personal.images.enabled=true");
    }

    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="recsys.personal.browser",havingValue="true")
    @Configuration(proxyBeanMethods=false) @EnableWebSecurity
    @Import({ServletWebServerFactoryAutoConfiguration.class,DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,JacksonAutoConfiguration.class,HttpMessageConvertersAutoConfiguration.class,
            GlobalExceptionHandler.class})
    static class Web {
        @Bean PersonalAccess access(){return new PersonalAccess(auth,scope);}
        @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
            return http.csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(a->a.anyRequest().authenticated())
                    .addFilterBefore(new InternalTokenAuthFilter(auth),AnonymousAuthenticationFilter.class).build();
        }
    }

    @Import({Web.class,PersonalDeliveryController.class,PersonalSearchController.class,PersonalImageController.class})
    static class Issuing {
        @Bean PreferenceAuthority preference(){return engine.users();}
        @Bean PersonalSearchService search(){return engine.search();}
        @Bean ImageQueryService images(){return engine.images();}
        @Bean VerifiedNaturalDeliveryService delivery(){return engine.service();}
    }

    @Import({Web.class,PersonalReceiptController.class})
    static class Accepting {
        @Bean VerifiedReceiptService receipt(){return receipts;}
    }
}
