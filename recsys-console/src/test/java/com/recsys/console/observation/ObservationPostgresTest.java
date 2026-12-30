package com.recsys.console.observation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.diagnosis.DiagnosisReport;
import com.recsys.console.diagnosis.DiagnosisService;
import com.recsys.console.persistence.config.ConsolePersistenceConfiguration;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.console.system.SystemMetricsProperties;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 实际 PostgreSQL、Redis 与回环 HTTP，身份平台和下游响应使用可控替身。 */
@Testcontainers(disabledWithoutDocker=true)
class ObservationPostgresTest {
    @Container static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static GenericContainer<?> cache = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static AnnotationConfigApplicationContext ctx;
    static JdbcTemplate db;
    static ObservationMapper mapper;
    static DataSourceTransactionManager transactions;
    static LettuceConnectionFactory lettuce;
    static ObjectMapper json = new ObjectMapper();
    static final String BASE = "/api/console/incidents";
    static final String TRACE = "ab".repeat(16);
    static final long NOW = 1700000000000L;

    HttpServer server;
    String addr;
    ResourceAccess access;
    DiagnosisService diagnosis;
    IncidentCollector collector;
    MockMvc mvc;
    AtomicInteger calls = new AtomicInteger();

    @BeforeAll static void setup() throws Exception {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        db = new JdbcTemplate(ds);
        db.execute(Files.readString(Path.of("src/main/resources/db/observation/V001__observation.sql")));
        transactions = new DataSourceTransactionManager(ds);
        ctx = new AnnotationConfigApplicationContext();
        ctx.getBeanFactory().registerSingleton("dataSource",ds);
        ctx.register(ConsolePersistenceConfiguration.class);
        ctx.refresh();
        mapper = ctx.getBean(ObservationMapper.class);
        lettuce = new LettuceConnectionFactory(cache.getHost(),cache.getMappedPort(6379));
        lettuce.afterPropertiesSet();
    }

    @AfterAll static void stop() {
        if (lettuce!=null) lettuce.destroy();
        if (ctx!=null) ctx.close();
    }

    @BeforeEach void before() throws Exception {
        db.execute("TRUNCATE obs_signal_cursor,obs_audit,obs_signal,obs_duty,obs_release,obs_slo,obs_trace,obs_feed CASCADE");
        db.execute("INSERT INTO obs_feed VALUES('studio','release','ads',now()+interval '1 hour'),('studio','logs','latency',now()+interval '1 hour')");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.start();
        addr = "http://127.0.0.1:"+server.getAddress().getPort();
        access = mock(ResourceAccess.class);
        when(access.actor()).thenReturn("actor-private");
        when(access.scope()).thenReturn("studio");
        when(access.allows(anyString(),anyString(),anyString())).thenReturn(true);
        diagnosis = mock(DiagnosisService.class);
        var options = new ObservationSettings(true,true,true,true,true,true,addr,List.of("latency"),
                Map.of("LIMIT","限流"),Map.of("ads-p99","published_query","recommendation-qps","traffic","recommendation-errorRate","errors"));
        collector = new IncidentCollector(options,access,diagnosis,mapper,transactions,new AuthProperties());
        var incidents = new IncidentController(mapper,options,access,
                new IncidentPages(new StringRedisTemplate(lettuce),json),json,transactions);
        var metrics = new SystemMetricsProperties();
        metrics.setPrometheusUrl(addr);
        var traces = new TraceController(options,mapper,access,json);
        var series = new MetricSeriesController(options,metrics,mapper,access,json);
        mvc = MockMvcBuilders.standaloneSetup(incidents,traces,series,
                        new DiagnosticAssistantController(traces,series,mapper,access))
                .setControllerAdvice(new ObservationFailureHandler(),new GlobalExceptionHandler()).build();
    }

    @AfterEach void close() { server.stop(0); }

    private void response(String path,String content) {
        server.createContext(path,e -> {
            calls.incrementAndGet();
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200,bytes.length);
            try (var out=e.getResponseBody()) { out.write(bytes); }
        });
    }

    @Test void rangeGapsDuplicatesReleasesAndSlo() throws Exception {
        response("/api/v1/query_range","""
            {"status":"success","data":{"resultType":"matrix","result":[{"values":[
            [1.001,"0"],[16.001,"12"],[16.001,"3"],[31.001,"NaN"],[901.001,"4"]]}]}}
            """);
        db.update("INSERT INTO obs_release VALUES('studio','ads',50000,'v2')");
        db.update("INSERT INTO obs_slo VALUES('studio','ads','p99',0,901001,0.99,1000,988,0.01)");
        String uri="/api/console/system/series?service=ads&metric=p99&fromMs=1001&toMs=901001";
        mvc.perform(get(uri)).andExpect(status().isOk()).andExpect(jsonPath("$.points.length()").value(61))
                .andExpect(jsonPath("$.points[0].value").value(0)).andExpect(jsonPath("$.points[1].value").isEmpty())
                .andExpect(jsonPath("$.points[60].value").value(4)).andExpect(jsonPath("$.releases[0].version").value("v2"))
                .andExpect(jsonPath("$.slo.good").value(988));
        mvc.perform(get(uri+"&service=ads")).andExpect(status().isBadRequest());
        mvc.perform(get(uri.replace("901001","901002"))).andExpect(status().isBadRequest());
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test void tracesRequireFullManifestBeforeCallingTempoAndStripTags() throws Exception {
        var manifest = """
                {"1111111111111111":{"service":"engine","resource":"r1","operation":"GET /api/{id}","startNs":"1000000"}}
                """;
        db.update("INSERT INTO obs_trace VALUES('studio',?,1000000,1200000,'1111111111111111',?::jsonb,now()+interval '1 hour')",
                TRACE,manifest);
        response("/api/traces/"+TRACE,"""
              {"batches":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"engine"}}]},
              "scopeSpans":[{"spans":[{"traceId":"%s","name":"private","spanId":"1111111111111111",
              "startTimeUnixNano":"1000000","endTimeUnixNano":"1200000","attributes":[{"key":"auth","value":"secret"}]}]}]}]}
              """.formatted(TRACE));
        String path="/api/console/traces/"+TRACE;
        when(access.allows("trace_resource","engine/r1","view")).thenReturn(false,true);
        mvc.perform(get(path)).andExpect(status().isNotFound());
        mvc.perform(get(path+"?url=untrusted")).andExpect(status().isBadRequest());
        assertThat(calls.get()).isZero();
        String jsonBody = mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.spans[0].operation").value("GET /api/{id}"))
                .andExpect(jsonPath("$.durationUs").value(200)).andReturn().getResponse().getContentAsString();
        assertThat(jsonBody).doesNotContain("private","secret","attributes");
    }

    @Test void evidenceRequiresStableReleaseAndRechecksAccess() throws Exception {
        var manifest = """
                {"1111111111111111":{"service":"engine","resource":"r1","operation":"GET /api/{id}","startNs":"901000000000"}}
                """;
        db.update("INSERT INTO obs_trace VALUES('studio',?,901000000000,901000200000,'1111111111111111',?::jsonb,now()+interval '1 hour')",
                TRACE,manifest);
        response("/api/traces/"+TRACE,"""
              {"batches":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"engine"}}]},
              "scopeSpans":[{"spans":[{"traceId":"%s","name":"private","spanId":"1111111111111111",
              "startTimeUnixNano":"901000000000","endTimeUnixNano":"901000200000","attributes":[{"key":"auth","value":"secret"}]}]}]}]}
              """.formatted(TRACE));
        String path="/api/console/traces/"+TRACE+"/evidence";
        db.execute("INSERT INTO obs_feed VALUES('studio','release','recommendation',now()+interval '1 hour')");
        db.execute("INSERT INTO obs_release VALUES('studio','recommendation',500,'v1')");
        String values = java.util.stream.IntStream.rangeClosed(0,60)
                .mapToObj(i -> "["+(1+i*15)+",\"0.25\"]").collect(java.util.stream.Collectors.joining(","));
        response("/api/v1/query_range","""
            {"status":"success","data":{"resultType":"matrix","result":[{"values":[%s]}]}}
            """.formatted(values));
        mvc.perform(get(path+"?query=foo")).andExpect(status().isBadRequest());
        assertThat(calls.get()).isZero();
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.release.version").value("v1"))
                .andExpect(jsonPath("$.peakQps").value(0.25));
        db.execute("INSERT INTO obs_release VALUES('studio','recommendation',6000,'v2')");
        mvc.perform(get(path)).andExpect(status().isServiceUnavailable());
        db.execute("DELETE FROM obs_release WHERE version='v2'");
        when(access.allows("trace_resource","engine/r1","view")).thenReturn(true,false,true);
        mvc.perform(get(path)).andExpect(status().isNotFound());
        server.removeContext("/api/v1/query_range");
        response("/api/v1/query_range","""
            {"status":"success","data":{"resultType":"matrix","result":[{"values":[]}]}}
            """);
        mvc.perform(get(path)).andExpect(status().isServiceUnavailable());
    }

    private ObservationMapper.Row collect() {
        db.execute("INSERT INTO obs_duty VALUES('studio','latency','m1','actor-private','甲'),('studio','latency','m2','alt','乙')");
        when(diagnosis.signalSnapshot()).thenReturn(new DiagnosisReport(DiagnosisReport.State.FAIL,
                List.of(new DiagnosisReport.Check("latency","secret",DiagnosisReport.State.FAIL,"private")), NOW));
        collector.sample();
        collector.sample();
        return mapper.active("studio","latency");
    }

    private MvcResult submit(String id,String command,String version,String action) throws Exception {
        String content = "{\"action\":\""+action+"\",\"commandId\":\""+command+"\",\"expectedVersion\":\""+version+"\""
                +(action.equals("TRANSFER")?",\"assigneeId\":\"m2\"":"")+"}";
        return mvc.perform(post(BASE+"/"+id+"/actions").contentType("application/json").content(content)).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception {
        return json.readTree(r.getResponse().getContentAsByteArray());
    }

    @Test void simultaneousClaimsOnlyChangeOneVersionThenReplayAfterTransferAndResolution() throws Exception {
        var row = collect();
        String id = row.incidentId();
        String url = BASE+"/"+id;
        var detail = mvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(jsonPath("$.incidentId").value(id))
                .andExpect(jsonPath("$.timeline.length()").value(1)).andReturn();
        assertThat(body(detail).toString()).doesNotContain("secret","private");
        List<String> commands = List.of(UUID.randomUUID().toString(),UUID.randomUUID().toString());
        CyclicBarrier gate = new CyclicBarrier(2);
        List<MvcResult> responses = new ArrayList<>();
        try (var workers=Executors.newFixedThreadPool(2)) {
            var results = commands.stream().map(c -> workers.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return submit(id,c,row.version(),"CLAIM");
            })).toList();
            for (var f : results) responses.add(f.get(15,TimeUnit.SECONDS));
        }
        assertThat(responses).extracting(r -> r.getResponse().getStatus()).containsExactlyInAnyOrder(200,409);
        int winner = responses.getFirst().getResponse().getStatus()==200 ? 0 : 1;
        String command = commands.get(winner);
        JsonNode original = body(responses.get(winner));
        mvc.perform(get(url+"/actions/"+commands.get(1-winner))).andExpect(jsonPath("$.state").value("REJECTED"));
        String transfer = UUID.randomUUID().toString();
        var moved = submit(id,transfer,original.get("version").asText(),"TRANSFER");
        assertThat(moved.getResponse().getStatus()).isEqualTo(200);
        assertThat(mapper.incident("studio",id).assignee()).isEqualTo("alt");
        var done = submit(id,UUID.randomUUID().toString(),body(moved).get("version").asText(),"RESOLVE");
        assertThat(done.getResponse().getStatus()).isEqualTo(200);
        assertThat(mapper.incident("studio",id).state()).isEqualTo("RESOLVED");
        assertThat(body(submit(id,command,row.version(),"CLAIM"))).isEqualTo(original);
        assertThat(submit(id,command,row.version(),"RESOLVE").getResponse().getStatus()).isEqualTo(409);
        assertThat(body(mvc.perform(get(url+"/actions/"+command)).andReturn())).isEqualTo(original);
        assertThat(mapper.timeline("studio",id)).hasSize(4);
        when(access.actor()).thenReturn("alt");
        mvc.perform(get(url+"/actions/"+command)).andExpect(status().isNotFound());
        collector.sample();
        assertThat(mapper.active("studio","latency")).isNull();
    }

    @Test void shortSnapshotQueryAndLogAuthorization() throws Exception {
        var row = collect();
        db.update("INSERT INTO obs_log(scope,incident_id,at_ms,service,level,summary_code,trace_id) VALUES('studio',?,?,'engine','INFO','LIMIT',?)",
                row.incidentId(),NOW,TRACE);
        String url = BASE+"/"+row.incidentId()+"/logs?fromMs="+(NOW-10)+"&toMs="+(NOW+10)+"&traceId="+TRACE;
        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].summary").value("限流"));
        when(access.allows("incident","latency","logs")).thenReturn(false);
        mvc.perform(get(url)).andExpect(status().isForbidden());
        db.update("""
                INSERT INTO obs_incident(scope,incident_id,check_key,source,severity,state,opened_at,last_seen_at,version)
                SELECT 'studio','id'||i,'latency','latency','WARN','RESOLVED',1,i,'v1' FROM generate_series(1,20) i
                """);
        var first = mvc.perform(get(BASE+"?limit=20")).andExpect(status().isOk()).andReturn();
        String cursor = body(first).get("nextCursor").asText();
        mvc.perform(get(BASE+"?limit=20&cursor="+cursor)).andExpect(jsonPath("$.items[0].incidentId").value("id1"));
        mvc.perform(get(BASE+"?limit=20&cursor="+cursor+"&state=OPEN")).andExpect(status().isConflict());
        when(access.actor()).thenReturn("alt");
        mvc.perform(get(BASE+"?limit=20&cursor="+cursor)).andExpect(status().isConflict());
    }

    @Test void rejectUnknownAndDuplicateFieldsAndRollbackOnAuditFailure() throws Exception {
        var row=collect();
        String id=row.incidentId(),command=UUID.randomUUID().toString();
        String prefix="{\"commandId\":\""+command+"\",\"expectedVersion\":\""+row.version()+"\",\"action\":\"CLAIM\",";
        for (String tail:List.of("\"action\":\"RESOLVE\"}","\"actor\":\"alt\"}","\"assigneeId\":\"m2\"}")) {
            mvc.perform(post(BASE+"/"+id+"/actions").contentType("application/json").content(prefix+tail))
                    .andExpect(status().isBadRequest());
        }
        db.execute("ALTER TABLE obs_audit ADD CONSTRAINT test_reject CHECK(operation<>'CLAIM')");
        try {
            var failed=submit(id,command,row.version(),"CLAIM");
            assertThat(failed.getResponse().getStatus()).isEqualTo(503);
            assertThat(body(failed).get("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(mapper.command("studio",UUID.fromString(command))).isNull();
            assertThat(mapper.active("studio","latency")).isEqualTo(row);
            assertThat(mapper.timeline("studio",id)).hasSize(1);
        } finally {
            db.execute("ALTER TABLE obs_audit DROP CONSTRAINT test_reject");
        }
    }

    @Test void truncatedTraceChecksLastResourceBeforeReturnAndKeepsRoot() throws Exception {
        var index=json.createObjectNode();
        var data=json.createObjectNode();
        var group=data.putArray("resourceSpans").addObject();
        group.putObject("resource").putArray("attributes").addObject().put("key","service.name")
                .putObject("value").put("stringValue","engine");
        var spans=group.putArray("scopeSpans").addObject().putArray("spans");
        String root="f".repeat(16);
        for(int i=1;i<=301;i++) {
            String span=i==301 ? root : "%016x".formatted(i);
            index.putObject(span).put("service","engine").put("resource",i==300?"outside":"inside")
                    .put("operation","request").put("startNs",1000000);
            var item=spans.addObject().put("spanId",span).put("traceId",TRACE)
                    .put("startTimeUnixNano",1000000).put("endTimeUnixNano",1100000);
            if(i!=301) item.put("parentSpanId",root);
        }
        db.update("INSERT INTO obs_trace VALUES('studio',?,1000000,1200000,?,?::jsonb,now()+interval '1 hour')",
                TRACE,root,index.toString());
        response("/api/traces/"+TRACE,data.toString());
        String path="/api/console/traces/"+TRACE;
        when(access.allows("trace_resource","engine/outside","view")).thenReturn(false,true);
        mvc.perform(get(path)).andExpect(status().isNotFound());
        assertThat(calls.get()).isZero();
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.spans.length()").value(300))
                .andExpect(jsonPath("$.spans[299].spanId").value(root));
    }

    @Test void staleFeedAndPartialResponsesDoNotBecomeHealthy() throws Exception {
        response("/api/v1/query_range","""
            {"status":"success","data":{"resultType":"matrix","result":[]}}
            """);
        db.execute("DELETE FROM obs_feed");
        mvc.perform(get("/api/console/system/series?service=ads&metric=p99&fromMs=0&toMs=900000"))
                .andExpect(status().isServiceUnavailable());
        JsonNode partial=json.readTree("""
           {"status":"success","warnings":["partial"],"data":{"resultType":"matrix","result":[]}}
           """);
        assertThatThrownBy(() -> MetricSeriesController.parse(partial,0,900000,15,true))
                .isInstanceOf(com.recsys.platform.web.PublicHttpException.class);
    }
}
