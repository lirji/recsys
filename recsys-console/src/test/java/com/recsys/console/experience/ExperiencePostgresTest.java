package com.recsys.console.experience;

import com.recsys.console.persistence.config.ConsolePersistenceConfiguration;
import com.recsys.console.persistence.mapper.primary.ExperienceMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.LinkedMultiValueMap;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用一次性 PostgreSQL 验证完整接收、并发、抑制和过期删除，测试政策仅存在于此容器。 */
@Testcontainers(disabledWithoutDocker=true)
class ExperiencePostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    static JdbcTemplate db;
    static AnnotationConfigApplicationContext context;
    static ExperienceMapper mapper;
    private ResourceAccess access;
    private ExperienceController controller;
    static final String EVENT="""
        {"build":"b1","routeTemplate":"/reports","metric":"http","resultClass":"ok",
         "valueBucket":"lt100","deviceClass":"mobile","sampleRate":0.1}
        """;

    @BeforeAll static void schema() {
        var source=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        db=new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/experience/V001__experience.sql")).execute(source);
        context=new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("dataSource",source);
        context.register(ConsolePersistenceConfiguration.class);
        context.refresh();
        mapper=context.getBean(ExperienceMapper.class);
    }

    @AfterAll static void close() { if(context!=null) context.close(); }

    @BeforeEach void pilot() {
        db.execute("TRUNCATE experience_minute,experience_policy");
        db.execute("""
            INSERT INTO experience_policy VALUES ('pilot','v1','test-only','b1','ACTIVE',true,
             now()-interval '1 hour',now()+interval '1 hour',now()+interval '1 day',
             60,0.1,4096,50,25,'/reports','http','EVENTS',2)
            """);
        access=mock(ResourceAccess.class);
        when(access.scope()).thenReturn("pilot");
        when(access.actor()).thenReturn("admin");
        when(access.allows("experience","b1","view")).thenReturn(true);
        controller=new ExperienceController(mapper,access,new DataSourceTransactionManager(db.getDataSource()),true,true,java.util.Optional.of(new ExperienceCleanup(mapper,access)));
    }

    void send(String... events) throws Exception {
        var request=new MockHttpServletRequest();
        request.setContent(("{\"events\":["+String.join(",",events)+"]}").getBytes(StandardCharsets.UTF_8));
        controller.receive(request);
    }

    ExperienceController.Summary summary() {
        var query=new LinkedMultiValueMap<String,String>();
        query.add("window","15m");
        return controller.summary(query);
    }

    @Test void suppressAndExpire() throws Exception {
        send(EVENT,EVENT);
        db.update("UPDATE experience_minute SET minute_ms=?-60000",mapper.minute());
        var s=summary();
        assertEquals(900000,s.toMs()-s.fromMs());
        assertEquals(2,s.rows().getFirst().count());
        assertEquals("/reports",s.rows().getFirst().routeTemplate());
        db.update("UPDATE experience_policy SET min_events=3");
        assertTrue(summary().rows().isEmpty());
        db.update("UPDATE experience_policy SET min_events=2");
        db.update("UPDATE experience_minute SET expires_at=now()-interval '1 minute'");
        assertTrue(summary().rows().isEmpty());
        db.update("UPDATE experience_minute SET expires_at=now()-interval '2 days'");
        assertEquals(503,assertThrows(PublicHttpException.class,()->send(EVENT)).getStatusCode().value());
        assertEquals(1,mapper.purge("pilot").getFirst().deleted());
        assertTrue(mapper.purge("pilot").isEmpty());
    }

    @Test void enforcePolicyAndRejectWholeBatch() throws Exception {
        for(String invalid:new String[]{EVENT.replace("0.1","1"),EVENT.replace("/reports","/feed"),
                EVENT.replace("/reports","/advertiser/1"),EVENT.replace("lt100","clsLow"),
                EVENT.replace("{","{\"identity\":0,"),EVENT.replace("{","{\"build\":\"b1\",")})
            assertThrows(PublicHttpException.class,()->send(EVENT,invalid));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM experience_minute",Integer.class));
        db.update("UPDATE experience_policy SET state='REVOKED'");
        assertEquals(403,assertThrows(PublicHttpException.class,()->send(EVENT)).getStatusCode().value());
        assertThrows(PublicHttpException.class,this::summary);
    }

    /** 数据备份早于撤权。目标库隔离恢复，仅在补齐最新审批状态、复删并验证后才可交回读端。 */
    @Test void restoreBeforeRevocationRequiresReapplyingPolicyAndPurge() throws Exception {
        send(EVENT,EVENT);
        var dump=PG.execInContainer("pg_dump","-U",PG.getUsername(),"-Fc","-t","experience_policy",
                "-t","experience_minute","-f","/tmp/experience.dump",PG.getDatabaseName());
        assertEquals(0,dump.getExitCode(),dump.getStderr());
        assertEquals(1,db.update("UPDATE experience_policy SET state='REVOKED',can_read=false WHERE scope='pilot'"));
        new ExperienceCleanup(mapper,access).purge();
        assertEquals(0,db.queryForObject("SELECT count(*) FROM experience_minute",Integer.class));
        try(var target=new PostgreSQLContainer<>("postgres:16-alpine");
            var restored=new AnnotationConfigApplicationContext()) {
            target.start();
            byte[] bytes=PG.copyFileFromContainer("/tmp/experience.dump",in->in.readAllBytes());
            target.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(bytes),"/tmp/restore.dump");
            var load=target.execInContainer("pg_restore","-U",target.getUsername(),"--exit-on-error",
                    "-d",target.getDatabaseName(),"/tmp/restore.dump");
            assertEquals(0,load.getExitCode(),load.getStderr());
            var source=new DriverManagerDataSource(target.getJdbcUrl(),target.getUsername(),target.getPassword());
            var isolated=new JdbcTemplate(source);
            assertEquals(2,isolated.queryForObject("SELECT sum(samples) FROM experience_minute",Integer.class));
            // 只按同一部署、版本与构建回放撤销记录。来源不可达或条件未命中时不能解封。
            var latest=db.queryForMap("SELECT scope,version,build,state FROM experience_policy WHERE scope='pilot'");
            assertEquals("REVOKED",latest.get("state"));
            assertEquals(1,isolated.update("UPDATE experience_policy SET state=?,can_read=false WHERE scope=? AND version=? AND build=?",
                    latest.get("state"),latest.get("scope"),latest.get("version"),latest.get("build")));
            restored.getBeanFactory().registerSingleton("dataSource",source);
            restored.register(ConsolePersistenceConfiguration.class);
            restored.refresh();
            var recovered=restored.getBean(ExperienceMapper.class);
            var cleanup=new ExperienceCleanup(recovered,access);
            controller=new ExperienceController(recovered,access,new DataSourceTransactionManager(source),true,true,
                    java.util.Optional.of(cleanup));
            assertThrows(PublicHttpException.class,this::summary);
            assertEquals(403,assertThrows(PublicHttpException.class,()->send(EVENT)).getStatusCode().value());
            cleanup.purge();
            assertTrue(recovered.purge("pilot").isEmpty());
            assertEquals(0,isolated.queryForObject("SELECT count(*) FROM experience_minute",Integer.class));
        }
    }

    @Test void concurrentBatchesCountExactly() throws Exception {
        try(var workers=Executors.newFixedThreadPool(4)) {
            var start=new CountDownLatch(1);
            var jobs=new java.util.ArrayList<Future<Integer>>();
            for(int i=0;i<8;i++) jobs.add(workers.submit(()->{
                start.await();
                send(EVENT,EVENT);
                return 1;
            }));
            start.countDown();
            for(var job:jobs) job.get(10,TimeUnit.SECONDS);
        }
        assertEquals(16,db.queryForObject("SELECT sum(samples) FROM experience_minute",Integer.class));
        db.update("UPDATE experience_policy SET actor_limit=1");
        assertEquals(429,assertThrows(PublicHttpException.class,()->send(EVENT,EVENT)).getStatusCode().value());
        db.update("UPDATE experience_policy SET state='REVOKED'");
        new ExperienceCleanup(mapper,access).purge();
        assertEquals(0,db.queryForObject("SELECT count(*) FROM experience_minute",Integer.class));
    }
}
