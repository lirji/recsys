package com.recsys.recengine.experiment;

import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实Redis/HTTP及方法授权验证旧200拒绝契约、安全码和写后未知结果。 */
@Testcontainers
class ExperimentAdminErrorTest {
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    @Configuration(proxyBeanMethods=false) @EnableMethodSecurity static class Security { }

    @BeforeAll static void prepare() {
        factory=new LettuceConnectionFactory(REDIS.getHost(),REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();factory.start();redis=new StringRedisTemplate(factory);
    }
    @AfterAll static void close(){factory.destroy();}
    @BeforeEach void reset(){redis.delete(RedisKeys.EXP_OVERRIDE);asRole("ADMIN");}
    @AfterEach void clearIdentity(){SecurityContextHolder.clearContext();}

    @Test void legacyWritesNeverTouchRedisEvenWithoutVersionService() throws Exception {
        redis.opsForHash().put(RedisKeys.EXP_OVERRIDE,"enabled","true");
        try(var context=context(redis,null)) {
            for(var request:requests()) mvc(context).perform(request).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));
            assertEquals(java.util.Map.of("enabled","true"),redis.opsForHash().entries(RedisKeys.EXP_OVERRIDE));
        }
    }
    @Test void nonAdminCannotReachAnyWriteDespiteValidSession() throws Exception {
        asRole("USER");
        try(var context=context(redis,null)) {
            for(var request:requests()) mvc(context).perform(request).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
            assertFalse(Boolean.TRUE.equals(redis.hasKey(RedisKeys.EXP_OVERRIDE)));
        }
    }
    private static List<MockHttpServletRequestBuilder> requests(){return List.of(
            post("/api/experiment/enabled").param("value","false"),
            post("/api/experiment/rank/enabled").param("value","false"),
            post("/api/experiment/rank/v1/weight").param("value","10"),
            delete("/api/experiment/override"));}
    private static AnnotationConfigApplicationContext context(StringRedisTemplate target,ExperimentOverrideService override){
        var context=new AnnotationConfigApplicationContext();context.register(Security.class);
        if(target!=null)context.registerBean(StringRedisTemplate.class,()->target);
        context.registerBean(ExperimentAdminController.class,()->new ExperimentAdminController(
                context.getBeanProvider(StringRedisTemplate.class),override==null?new ExperimentOverrideService(context.getBeanProvider(StringRedisTemplate.class)):override,
                new ExperimentProperties()));
        context.refresh();return context;
    }
    private static MockMvc mvc(AnnotationConfigApplicationContext context){return MockMvcBuilders
            .standaloneSetup(context.getBean(ExperimentAdminController.class)).setControllerAdvice(new GlobalExceptionHandler()).defaultRequest(get("/").accept(MediaType.APPLICATION_JSON)).build();}
    private static void asRole(String role){SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("test-admin","unused",List.of(new SimpleGrantedAuthority("ROLE_"+role))));}
}
