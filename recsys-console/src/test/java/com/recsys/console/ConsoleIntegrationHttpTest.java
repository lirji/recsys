package com.recsys.console;

import com.lrj.authz.protocol.*;
import com.recsys.platform.security.InternalToken;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实回环 HTTP 和 PG，只有授权平台使用可撤销的测试关系。 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "server.address=127.0.0.1","spring.config.import=","spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false","spring.cloud.nacos.config.import-check.enabled=false",
        "recsys.integration.scope=isolated","recsys.security.internal-secret="+ConsoleIntegrationHttpTest.SECRET,
        "recsys.console.observation.incidents=true","recsys.console.observation.actions=true",
        "recsys.console.observation.traces=true","recsys.console.observation.series=true",
        "recsys.console.observation.tempo-url=http://127.0.0.1:1",
        "recsys.console.experiment-context.enabled=true","recsys.console.experience.enabled=true",
        "recsys.console.experience.send=true","recsys.console.experience.read=true","recsys.console.experience.cleanup=true"
})
@Testcontainers(disabledWithoutDocker=true)
class ConsoleIntegrationHttpTest {
    static final String SECRET="isolated-console-test-only-secret";
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("db/experience/V001__experience.sql");

    @DynamicPropertySource static void pg(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",PG::getJdbcUrl);
        r.add("spring.datasource.username",PG::getUsername);
        r.add("spring.datasource.password",PG::getPassword);
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate db;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;
    @MockBean AuthzEngine authz;
    @Autowired com.recsys.console.experience.ExperienceController experience;

    /** 清理任务没有请求身份，不能继承 HTTP 操作的角色拦截。 */
    @Test void schedulerRunsWithoutRequest() {
        assertDoesNotThrow(experience::expireQuotas);
    }

    private ResponseEntity<String> send(String actor,String scene) {
        var headers=new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Internal-Auth",InternalToken.mint(actor,"ADMIN",scene,300,Instant.now().getEpochSecond(),SECRET));
        var body="""
            {"events":[{"build":"test1","routeTemplate":"/reports","metric":"http","valueBucket":"lt100",
             "resultClass":"ok","deviceClass":"desktop","sampleRate":0.5}]}
            """;
        return http.postForEntity("/api/console/experience/batches",new HttpEntity<>(body,headers),String.class);
    }

    @Test void protectAllRoutesAndRecheckBeforeCollection() {
        var paths=requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(mapping -> mapping.getPatternValues().stream()).toList();
        for(String route:List.of("/traces/{traceId}","/system/series","/incidents","/incidents/{id}",
                "/incidents/{id}/logs","/incidents/{id}/actions","/incidents/{id}/actions/{commandId}",
                "/report/experiment-context","/experience/batches","/experience/summary")) {
            assertTrue(paths.contains("/api/console"+route),route);
            String actual=route.replaceAll("\\{[^}]+}","1");
            var result=http.getForEntity("/api/console"+actual,String.class);
            assertEquals(401,result.getStatusCode().value(),route);
            assertTrue(result.getHeaders().getCacheControl().contains("no-store"));
        }
        db.execute("""
            INSERT INTO experience_policy VALUES ('isolated','v1','fixture','test1','ACTIVE',true,
                now()-interval '1 hour',now()+interval '1 hour',now()+interval '1 day',
                60,0.5,4096,50,25,'/reports','http','EVENTS',2,1)
            """);
        when(authz.check(SubjectRef.user("alice"),"send",ResourceRef.of("experience","v1/isolated/dGVzdDE"),
                Consistency.fullyConsistent())).thenReturn(true,false);
        assertEquals(403,send("bob","edge").getStatusCode().value());
        assertEquals(403,send("alice","service").getStatusCode().value());
        assertEquals(204,send("alice","edge").getStatusCode().value());
        assertEquals(403,send("alice","edge").getStatusCode().value());
        assertEquals(1,db.queryForObject("SELECT sum(samples) FROM experience_minute",Integer.class));
    }
}
