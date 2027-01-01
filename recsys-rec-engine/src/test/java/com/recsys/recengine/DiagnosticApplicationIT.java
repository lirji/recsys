package com.recsys.recengine;

import com.fasterxml.jackson.databind.*;
import com.lrj.authz.protocol.AuthzEngine;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.recall.*;
import com.recsys.recall.channel.I2iRecaller;
import com.recsys.recall.channel.SwingRecaller;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.platform.security.InternalToken;
import com.recsys.rank.*;
import com.recsys.content.ContentService;
import com.recsys.common.feature.FeatureService;
import com.recsys.recengine.ad.AdServingGateway;
import com.recsys.recengine.experiment.*;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 以应用真实安全链和 HTTP 编解码检查诊断。存储只指向本次独占容器。 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false","spring.kafka.listener.auto-startup=false"})
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class DiagnosticApplicationIT {
    @Container static final PostgreSQLContainer<?> PG = RecommendIntegrationTest.POSTGRES;
    @Container static final GenericContainer<?> REDIS = RecommendIntegrationTest.REDIS;
    private static final String RELEASE = "demo:01234567-1234-1234-1234-123456789012";
    private static final String SECRET = UUID.randomUUID().toString();
    private static final String PATH = "/api/debug/decisions?mode=";

    @org.junit.jupiter.api.io.TempDir static Path bundle;
    @Autowired OnnxRankService onnx;

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** 使用仓库五维测试模型和真实校验清单，模型文件不进入生产包。 */
    private static void mountModel(DynamicPropertyRegistry r) throws Exception {
        var dir = Files.createDirectories(bundle.resolve("model"));
        var model = Base64.getDecoder().decode(Files.readString(Path.of("../recsys-rank/src/test/resources/ctr-probe.base64")).trim());
        var order = new ObjectMapper().writeValueAsBytes(FeatureAssembler.FEATURE_ORDER);
        Files.write(dir.resolve("model.onnx"),model);
        Files.write(dir.resolve("feature_order.json"),order);
        var manifest = Files.writeString(bundle.resolve("manifest.json"),"""
            {"schemaVersion":1,"host":"rec-engine","bundleId":"probe","scope":"demo",
             "datasetId":"synthetic-v2","featureVersion":"%s","vectorVersion":"none","codeRevision":"test",
             "strategies":[{"code":"onnx","required":true,"probeRef":"catalog-a","files":[
               {"path":"model/model.onnx","sha256":"%s"},{"path":"model/feature_order.json","sha256":"%s"}]}]}
            """.formatted(RELEASE,hash(model),hash(order)));
        var digest = hash(Files.readAllBytes(manifest));
        r.add("recsys.rank.onnx-bundle-dir",bundle::toString);
        r.add("recsys.rank.onnx-bundle-sha256",() -> digest);
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry r) throws Exception {
        RecommendIntegrationTest.props(r);
        mountModel(r);
        r.add("recsys.business.versioned-interests", () -> true);
        r.add("recsys.business.preview", () -> true);
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("../docker/compose.decision-extensions.yml"));
        var config = Objects.requireNonNull(yaml.getObject());
        String prefix = "services.rec-engine.environment.";
        for (var name : List.of("recsys.security.enabled","recsys.debug.decisions.enabled",
                "recsys.debug.decisions.isolation-required","recsys.feedback.policy")) {
            String key = prefix + name.toUpperCase(Locale.ROOT).replace('.','_').replace("-","");
            if (config.containsKey(key)) r.add(name, () -> config.getProperty(key));
        }
        assertEquals("${DEBUG_EXTENDED:-true}",config.getProperty(prefix+"RECSYS_DEBUG_DECISIONS_EXTENDED"));
        r.add("recsys.debug.decisions.extended", () -> true);
        r.add("recsys.debug.decisions.test-user", () -> 7);
        r.add("recsys.feature.release", () -> RELEASE);
        r.add("recsys.security.internal-secret", () -> SECRET);
        r.add("recsys.integration.scope", () -> "demo");
        String manifest = "v2|"+"a".repeat(64)+"|1|1|1|1|1|"+"b".repeat(64);
        assertEquals(0,REDIS.execInContainer("redis-cli","SET",FeatureRelease.parse(RELEASE).manifest(),manifest).getExitCode());
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired I2iRecaller i2i;
    @Autowired SwingRecaller swing;
    @Autowired MeterRegistry metrics;
    @Autowired ObjectMapper json;
    @MockBean AuthzEngine authz;
    @MockBean EmbeddingClient embedding;
    @SpyBean ExposureLogger exposures;
    @SpyBean ExperimentService experiments;
    @SpyBean ShadowRankRunner shadow;
    @SpyBean AdServingGateway ads;
    @SpyBean RecommendOrchestrator recommendation;
    @SpyBean SearchAdsOrchestrator advertising;
    @SpyBean FeedOrchestrator feed;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private JsonNode call(String path, String body, String role, String scene, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(10));
        if (role != null) request.header("X-Internal-Auth",InternalToken.mint("operator",role,scene,60,
                Instant.now().getEpochSecond(),SECRET));
        if (body != null) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(expected,response.statusCode(),path);
        if (expected != 200) return null;
        assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        return json.readTree(response.body());
    }

    /** 只在测试容器执行仓库现有迁移。语句级序列不随事务回滚，可识别先写再删或写入后回滚。 */
    private void installProbes() throws Exception {
        var files = new ArrayList<Path>();
        files.add(Path.of("../recsys-offline/sql/02_ad_schema.sql"));
        for (String dir : List.of("console/src/main/resources/db/business", "ad/src/main/resources/db/ad-billing",
                "rec-engine/src/main/resources/db/engine-delivery","rec-engine/src/main/resources/db/legacy-delivery",
                "behavior/src/main/resources/db/behavior-events","behavior/src/main/resources/db/legacy-delivery")) {
            try (var entries = Files.list(Path.of("../recsys-"+dir))) {
                entries.filter(p -> p.toString().endsWith(".sql")).sorted().forEach(files::add);
            }
        }
        try (var connection = jdbc.getDataSource().getConnection(); var sql = connection.createStatement()) {
            for (var path : files) {
                var bytes = Files.readAllBytes(path);
                var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                sql.execute("SET recsys.migration_sha256='"+hash+"'");
                sql.execute(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
            }
            sql.execute("""
                CREATE SEQUENCE diagnostic_writes;
                CREATE FUNCTION count_diagnostic_writes() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval('diagnostic_writes'); RETURN NULL; END $$;
                DO $$ DECLARE t record; BEGIN
                    FOR t IN SELECT * FROM pg_tables WHERE schemaname IN ('public','legacy_delivery_v1','legacy_inbox_v1')
                    LOOP
                        EXECUTE format('CREATE TRIGGER watch_dml BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON %I.%I
                            FOR EACH STATEMENT EXECUTE FUNCTION count_diagnostic_writes()', t.schemaname,t.tablename);
                    END LOOP;
                END $$;
                """);
        }
        for (String table : List.of("ad_budget_account","ad_budget_reservation","ad_billing_ledger","ad_click_ledger",
                "ad_billing_outbox","ad_uplift_assignment","ad_contract","ad_creative","engine_feed_delivery",
                "behavior_event_outbox","legacy_delivery_v1.outbox","legacy_inbox_v1.batch","user_behavior"))
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='watch_dml' AND tgrelid=?::regclass",Integer.class,table));
    }

    private String redis(String... args) throws Exception {
        var command = new ArrayList<>(List.of("redis-cli","--raw"));
        command.addAll(List.of(args));
        var result = REDIS.execInContainer(command.toArray(String[]::new));
        assertEquals(0,result.getExitCode());
        return result.getStdout().trim();
    }

    private record Snapshot(long writes, String account, Map<String,Long> metrics, List<String> commands,
                            String keys, String attribution) {}

    private Snapshot snapshot(String id) throws Exception {
        var counters = new TreeMap<String,Long>();
        metrics.getMeters().forEach(meter -> {
            if (!meter.getId().getName().startsWith("recsys.")) return;
            var key = meter.getId().toString();
            if (meter instanceof io.micrometer.core.instrument.Counter c)
                counters.put(key,Double.doubleToLongBits(c.count()));
            if (meter instanceof io.micrometer.core.instrument.Timer t) counters.put(key,t.count());
        });
        // 指令次数可捕获键值相同的回填、续期和先写后删。排除探针和连接维护自身的只读调用。
        var commands = redis("INFO","commandstats").lines()
                .filter(line -> line.startsWith("cmdstat_") && !line.matches("cmdstat_(info|ping|client[^:]*|hello|keys|get|select):.*"))
                .map(line -> line.split(",")[0]).sorted().toList();
        return new Snapshot(jdbc.queryForObject("SELECT last_value FROM diagnostic_writes",Long.class),
                jdbc.queryForObject("SELECT xmin::text || row_to_json(a)::text FROM ad_budget_account a",String.class),
                counters,commands,redis("KEYS","*").lines().sorted().toList().toString(),redis("GET",RedisKeys.exposure(id)));
    }

    /** 对照请求经生产曝光组件写行为行、归因和计数，等待异步提交完成后再取基线。 */
    private Snapshot control(String id) throws Exception {
        jdbc.update("INSERT INTO ad_budget_account VALUES ('SANDBOX',7,current_date,'CNY',100,0,0,0,now())");
        var before = snapshot(id);
        jdbc.update("UPDATE ad_budget_account SET version=version+1 WHERE advertiser_id=7");
        exposures.log(7,"feed","",List.of(new RecommendItem(9,1,List.of("HOT"),"control",id)));
        long end = System.nanoTime()+Duration.ofSeconds(10).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM user_behavior WHERE exposure_id=?",Integer.class,id)==0) {
            assertTrue(System.nanoTime()<end,"对照曝光未落库");
            Thread.sleep(25);
        }
        var after = snapshot(id);
        assertTrue(after.writes >= before.writes+2);
        assertNotEquals(before.account,after.account);
        assertFalse(after.attribution.isBlank());
        assertNotEquals(before.commands,after.commands);
        assertNotEquals(before.keys,after.keys);
        assertNotEquals(before.metrics,after.metrics);
        return after;
    }

    /** 先用同一冻结倒排走真实 Redis 通道，清除索引后再发诊断请求，排除线上读取回退。 */
    private Map<String,List<RecallItem>> expectedRecall() throws Exception {
        var expected = new HashMap<String,List<RecallItem>>();
        var seeds = DiagnosticSnapshotReader.SEEDS;
        var context = new RecallContext(7,3,"feed",List.of(),Map.of(),null,seeds);
        for (var channel : List.of(i2i,swing)) {
            String name = channel.channel().name();
            var keys = new ArrayList<String>();
            for (var seed : seeds) {
                String key = FeatureRelease.parse(RELEASE).prefix() +
                        (channel == i2i ? RedisKeys.i2i(seed) : RedisKeys.swing(seed));
                keys.add(key);
                for (var hit : DiagnosticSnapshotReader.INDEX.get(name).get(seed))
                    assertEquals("1",redis("ZADD",key,Double.toString(hit.score()),Long.toString(hit.itemId())));
            }
            var rows = channel.recall(context).stream().sorted(Comparator.comparingDouble(RecallItem::recallScore)
                    .reversed().thenComparingLong(RecallItem::itemId)).limit(3).toList();
            assertEquals(3,rows.size());
            expected.put(name,rows);
            for (var key : keys) assertEquals("1",redis("DEL",key));
        }
        return expected;
    }

    /** 旧比较器和扩展 HTTP 必须逐行同序同分，重排返回值保留四位小数。 */
    private void assertModelParity(JsonNode batch) {
        var ids = DiagnosticSnapshotReader.IDS;
        var snapshot = DiagnosticSnapshotReader.read("feed",ids);
        var features = mock(FeatureService.class);
        var content = mock(ContentService.class);
        when(features.userFeatures(7)).thenReturn(DiagnosticSnapshotReader.PROFILE);
        when(features.itemFeatures(ids)).thenReturn(snapshot.features());
        when(content.findByIds(ids)).thenReturn(snapshot.items());
        var legacy = RankComparison.compare(7,ids,features,content,
                new RuleRankService(features,content,new RankProperties()),onnx);
        assertTrue(legacy.comparable());
        assertTrue(batch.path("comparable").asBoolean());
        assertEquals(legacy.artifact(),batch.at("/sides/1/artifact").asText());
        assertEquals(legacy.rows().size(),batch.path("diff").size());
        for (var item : legacy.rows()) {
            var row = batch.at("/sides/1/items/"+(item.modelPosition()-1));
            assertEquals(item.itemId(),row.path("itemId").asLong());
            assertEquals(Math.round(item.modelScore()*10000d)/10000d,row.path("score").asDouble());
            var change = batch.at("/diff/"+(item.rulePosition()-1));
            assertEquals(item.itemId(),change.path("itemId").asLong());
            assertEquals(item.gained().intValue(),change.get("delta").asInt());
        }
    }

    @Test void authenticatedDiagnosticsCannotEnterBusinessServices() throws Exception {
        installProbes();
        // 在同一份 DML、曝光与频控探针下验证兴趣预览，初始化放在基线之前。
        jdbc.execute("""
            INSERT INTO business_deployment(scope) VALUES ('demo');
            INSERT INTO app_user(user_id,profile) VALUES (7,'{"categories":["A"]}')
                ON CONFLICT(user_id) DO UPDATE SET profile=excluded.profile;
            INSERT INTO business_batch(scope,ref,kind,facts,cutoff) VALUES
                ('demo','interest-v1','PREVIEW','[{"id":"101","category":"A"},{"id":"102","category":"B"}]',now());
            """);
        var expected = expectedRecall();
        String id = UUID.randomUUID().toString();
        var baseline = control(id);
        clearInvocations(exposures,experiments,shadow,ads,recommendation,advertising,feed,embedding,authz);
        call(PATH+"capabilities","{}",null,"edge",401);
        call(PATH+"capabilities","{}","USER","edge",403);
        call(PATH+"capabilities","{}","ADMIN","internal",403);
        verifyNoInteractions(authz);
        when(authz.check(any(),eq("view"),any(),any())).thenReturn(true);
        String preview = "/api/debug/preview";
        String draft = """
                {"userId":"7","categories":["B"],"expectedVersion":"0"}
                """;
        call(preview,draft,"USER","edge",403);
        call(preview,draft,"ADMIN","edge",403);
        when(authz.check(any(),eq("diagnose"),any(),any())).thenReturn(true);
        var diff = call(preview,draft,"ADMIN","edge",200);
        assertEquals("101",diff.at("/before/0").asText());
        assertEquals("102",diff.at("/after/0").asText());
        assertEquals(baseline,snapshot(id));
        var caps = call(PATH+"capabilities","{}","ADMIN","edge",200);
        assertEquals(6,caps.get("options").size());
        for (String path : List.of("recommend?userId=7&explain=true","recommend?userId=7&rankStrategy=v1",
                "search?q=test","search-ads?q=test","feed?userId=7"))
            call("/api/"+path,null,"ADMIN","edge",403);
        for (String path : List.of("click","conversion")) call("/api/ad/"+path,"{}","ADMIN","edge",403);

        String last = null;
        for (var option : caps.get("options")) {
            String mode = option.get("mode").asText();
            var sides = switch (mode) {
                case "RANK" -> List.of(Map.of("rank","v1","rerank","none"),Map.of("rank","onnx","rerank","none"));
                case "NATURAL" -> List.of(Map.of("rank","v1","rerank","none"));
                case "RECALL" -> List.of(Map.of("channel","I2I"),Map.of("channel","SWING"));
                default -> List.of(Map.of("scenarioRef",option.at("/scenarioRefs/0").asText()));
            };
            var body = json.writeValueAsString(Map.of("revision",caps.get("revision"),"mode",mode,
                    "scene",option.get("scene"),"fixtureRef",option.get("fixtureRef"),"size",mode.equals("RANK") ? DiagnosticSnapshotReader.IDS.size() : 3,"sides",sides));
            var batch = call(PATH+"compare",body,"ADMIN","edge",200);
            assertEquals(mode,batch.get("mode").asText());
            assertEquals(sides.size(),batch.get("sides").size());
            if (mode.equals("RANK")) assertModelParity(batch);
            if (mode.equals("RECALL")) for (var side : batch.get("sides")) {
                var reference = expected.get(side.get("served").asText());
                assertEquals(reference.size(),side.get("items").size());
                for (int i=0;i<reference.size();i++) {
                    var hit = side.get("items").get(i);
                    assertEquals(reference.get(i).itemId(),hit.get("itemId").asLong());
                    assertEquals(reference.get(i).recallScore(),hit.get("score").asDouble());
                }
            }
            last = json.writeValueAsString(Map.of("batchId",batch.get("batchId")));
            assertEquals(batch,call(PATH+"history",last,"ADMIN","edge",200));
        }
        // 排序对照也必须通过只读探针，尤其不能回到线上嵌入查询。
        var vectors = call(PATH+"compare",json.writeValueAsString(Map.of("revision",caps.get("revision"),
                "mode","RANK","scene","feed","fixtureRef","catalog-a","size",3,"sides",List.of(
                Map.of("rank","v1","rerank","mmr"),Map.of("rank","v1","rerank","dpp")))),"ADMIN","edge",200);
        assertTrue(vectors.get("comparable").asBoolean());
        assertEquals(6,vectors.get("diff").size());
        assertEquals("9",vectors.at("/sides/0/items/1/itemId").asText());
        assertEquals("3",vectors.at("/sides/1/items/1/itemId").asText());
        when(authz.check(any(),eq("view"),any(),any())).thenReturn(false);
        call(PATH+"history",last,"ADMIN","edge",403);
        verifyNoInteractions(exposures,experiments,shadow,ads,recommendation,advertising,feed,embedding);
        assertEquals(baseline,snapshot(id));
    }
}
