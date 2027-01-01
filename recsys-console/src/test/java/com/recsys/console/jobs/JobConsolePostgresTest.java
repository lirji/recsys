package com.recsys.console.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 独占运行账，使用只有投影和受理权限的数据库账号驱动真实 HTTP 控制器。 */
@Testcontainers
class JobConsolePostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final String PIN="a".repeat(64), DATA="b".repeat(64);
    static final String BASE="/api/console/";
    static final String INTENT="""
            {"pipeline":"RELEASE_AUDIT","planId":"%s","action":"RUN","datasetId":"%s",
            "window":"2020-01-01T00:00:00Z","expectedVersion":"0"}
            """.formatted(PIN,DATA);
    static JdbcTemplate db,restricted;
    static JobConsoleStore store;
    static LettuceConnectionFactory cache;
    ResourceAccess access;
    MockMvc mvc;

    @BeforeAll static void start() throws Exception {
        db=new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        try (var migrations=Files.list(Path.of("../recsys-offline/src/main/resources/db/jobs"))) {
            for (var file:migrations.sorted().toList()) {
                if (file.toString().endsWith(".sql")) db.execute(Files.readString(file));
            }
        }
        String pwd=UUID.randomUUID().toString();
        db.execute("CREATE ROLE ops_console LOGIN PASSWORD '"+pwd+"'");
        db.execute("GRANT USAGE ON SCHEMA jobs_api_v1 TO ops_console");
        db.execute("GRANT SELECT ON jobs_api_v1.plans,jobs_api_v1.runs,jobs_api_v1.steps,jobs_api_v1.attempts,"+
                "jobs_api_v1.metrics,jobs_api_v1.job_command TO ops_console");
        db.execute("GRANT INSERT(scope,command_id,actor,action,plan_id,requested_run,expected_version,fingerprint) "+
                "ON jobs_api_v1.job_command TO ops_console");
        db.execute("GRANT INSERT(scope,actor,operation,resource) ON jobs_api_v1.job_access TO ops_console");
        restricted=new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),"ops_console",pwd));
        store=new JobConsoleStore(PG.getJdbcUrl(),"ops_console",pwd);
        cache=new LettuceConnectionFactory(REDIS.getHost(),REDIS.getMappedPort(6379));
        cache.afterPropertiesSet();
        cache.start();
    }
    @AfterAll static void close() {
        if (cache!=null) cache.destroy();
        if (store!=null) store.close();
    }
    @BeforeEach void seed() {
        db.execute("TRUNCATE jobs_v1.plan CASCADE");
        for (int i=1;i<=3;i++) {
            db.update("INSERT INTO jobs_v1.plan(plan_id,scope,pipeline,business_window,dataset_id,input_digest,revision) VALUES "+
                    "(?,'a','RELEASE_AUDIT',1577836800,?,?,?)",i==1?PIN:String.valueOf(i).repeat(64),DATA,DATA,i);
        }
        access=mock(ResourceAccess.class);
        when(access.scope()).thenReturn("a");
        when(access.actor()).thenReturn("actor");
        mvc=MockMvcBuilders.standaloneSetup(new JobConsoleController(store,access,new StringRedisTemplate(cache),true)).build();
    }

    @Test void scopeAndActorBoundCursorAndDetailProjection() throws Exception {
        var first=mvc.perform(get(BASE+"job-plans?limit=1")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.items[0].position").doesNotExist())
                .andExpect(jsonPath("$.items[0].window").value("2020-01-01T00:00:00Z"))
                .andReturn().getResponse().getContentAsString();
        String cursor=new ObjectMapper().readTree(first).get("nextCursor").asText();
        String path=BASE+"job-plans?limit=1&cursor="+cursor;
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].revision").value("2"));
        mvc.perform(get(path+"&window=2020-01-01T00:00:00Z")).andExpect(status().isConflict());
        when(access.actor()).thenReturn("other");
        mvc.perform(get(path)).andExpect(status().isConflict());
        mvc.perform(get(BASE+"jobs?limit=1&limit=2")).andExpect(status().isBadRequest());
        var id=UUID.randomUUID();
        db.update("INSERT INTO jobs_v1.job_run(run_id,plan_id,version,state) VALUES (?,?,2,'FAILED')",id,PIN);
        db.update("INSERT INTO jobs_v1.job_step(run_id,step,ordinal,parts,state) VALUES (?,'FEATURES',1,1,'FAILED')",id);
        db.update("INSERT INTO jobs_v1.job_attempt(run_id,fence,owner_id,trigger_ref,trace_id,state) VALUES (?,1,?,'cli','trace','FAILED')",
                id,UUID.randomUUID());
        mvc.perform(get(BASE+"jobs?state=FAILED")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].version").value("2"));
        mvc.perform(get(BASE+"jobs/"+id)).andExpect(status().isOk()).andExpect(jsonPath("$.steps[0].step").value("FEATURES"))
                .andExpect(jsonPath("$.attempts[0].traceId").value("trace"));
        mvc.perform(get(BASE+"jobs/"+id)).andExpect(jsonPath("$.run.rankSha").doesNotExist());
        db.update("INSERT INTO jobs_v1.quality_report VALUES (?,'a','test','release-v1',1577836800,1,'f1',?,'none','none',?,'none',1,now())",id,DATA,PIN);
        mvc.perform(get(BASE+"jobs/"+id)).andExpect(jsonPath("$.run.rankSha").value(PIN))
                .andExpect(jsonPath("$.run.featureRelease").value("f1"));
        when(access.scope()).thenReturn("b");
        mvc.perform(get(BASE+"jobs/"+id)).andExpect(status().isNotFound());
        mvc.perform(get(BASE+"job-plans")).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test void simultaneousCommandsAndLostResponseKeepSameReceiptAndReauthorize() throws Exception {
        String url=BASE+"job-commands/"+UUID.randomUUID();
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(INTENT)).andExpect(status().isConflict());
        db.update("INSERT INTO jobs_api_v1.job_command(scope,command_id,actor,action,plan_id,expected_version,fingerprint,state) "+
                "VALUES ('a',?,'actor','VALIDATE',?,0,?,'SUCCEEDED')",UUID.randomUUID(),PIN,PIN);
        when(access.allows("pipeline","RELEASE_AUDIT","run")).thenReturn(true);
        mvc.perform(get(BASE+"job-access")).andExpect(jsonPath("$[0]").value("RUN"));
        try (var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            java.util.concurrent.Callable<String> action=()->{
                assertTrue(start.await(5,TimeUnit.SECONDS));
                return mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(INTENT))
                        .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("ACCEPTED"))
                        .andExpect(jsonPath("$.actor").doesNotExist()).andExpect(jsonPath("$.fingerprint").doesNotExist())
                        .andReturn().getResponse().getContentAsString();
            };
            var a=pool.submit(action);
            var b=pool.submit(action);
            start.countDown();
            assertEquals(a.get(12,TimeUnit.SECONDS),b.get(12,TimeUnit.SECONDS));
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM jobs_api_v1.job_command WHERE action='RUN'",Integer.class));
        mvc.perform(get(url)).andExpect(status().isAccepted());
        mvc.perform(get(BASE+"job-commands")).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
        db.update("UPDATE jobs_api_v1.job_command SET state='SUCCEEDED',version=3");
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(INTENT)).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("3"));
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(INTENT.replace("RUN","VALIDATE")))
                .andExpect(status().isConflict());
        doThrow(new PublicHttpException(ErrorCode.FORBIDDEN)).when(access).require("pipeline","RELEASE_AUDIT","run");
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(INTENT)).andExpect(status().isForbidden());
        when(access.actor()).thenReturn("other");
        mvc.perform(get(url)).andExpect(status().isNotFound());
        doThrow(new PublicHttpException(ErrorCode.FORBIDDEN)).when(access).require("pipeline","RELEASE_AUDIT","view");
        mvc.perform(get(url)).andExpect(status().isForbidden());
    }

    @Test void badIntentDoesNotWriteAndConsoleAccountCannotRunOrReadPayloads() throws Exception {
        String url=BASE+"job-commands/"+UUID.randomUUID();
        for (String body:new String[]{INTENT.replaceFirst("\\{","{\"job\":\"import-items\","),
                INTENT.replaceFirst("\\{","{\"action\":\"RUN\","),INTENT.replace("\"0\"","0"),
                INTENT.replace("RELEASE_AUDIT","other"),INTENT.replace("RUN","CANCEL")}) {
            mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content("x".repeat(4097))).andExpect(status().isPayloadTooLarge());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM jobs_api_v1.job_command",Integer.class));
        assertThrows(DataAccessException.class,()->restricted.execute("UPDATE jobs_api_v1.job_command SET state='SUCCEEDED'"));
        assertThrows(DataAccessException.class,()->restricted.execute("SELECT payload FROM jobs_v1.job_checkpoint"));
        assertThrows(DataAccessException.class,()->restricted.execute("UPDATE jobs_v1.job_run SET state='SUCCEEDED'"));
    }
}
