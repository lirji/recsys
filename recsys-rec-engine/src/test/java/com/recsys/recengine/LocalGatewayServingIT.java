package com.recsys.recengine;

import com.recsys.recengine.filter.seen.GatewayLiveProbe;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.experiment.ExposureAttribution;
import com.recsys.recengine.experiment.ExperimentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 从项目原始评分构建固定特征代，经独立网关验证自然推荐交付。只允许写本用例的容器。 */
@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "logging.level.recsys.recall.timing=DEBUG", "server.address=127.0.0.1", "management.tracing.enabled=false",
        "spring.cloud.nacos.config.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.service-registry.auto-registration.enabled=false",
        "recsys.feedback.policy=v2", "recsys.rank.evidence-enabled=true", "recsys.rank.evidence-build=local-gateway",
        "recsys.query.llm.enabled=false", "recsys.rank.strategy=v1", "recsys.experiment.enabled=true"})
class LocalGatewayServingIT {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    @Container static final GenericContainer<?> CACHE = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @TempDir static Path directory;
    @LocalServerPort int port;
    private final RecallQueryProbe queries = new RecallQueryProbe();
    @Autowired java.util.Map<String, org.apache.ibatis.session.SqlSessionFactory> factories;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.recsys.recall.PublishedRecall published;
    @Autowired com.recsys.recengine.filter.SeenItemsSource source;
    @Autowired StringRedisTemplate redis;
    @Autowired ExperimentService experiments;
    @Autowired ObjectMapper json;
    @Autowired io.micrometer.core.instrument.MeterRegistry metrics;
    @MockBean com.recsys.common.embedding.EmbeddingClient embeddings;
    @MockBean com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper ads;

    /** 先发布独占训练数据和特征，再让 Spring 的读方绑定不可变代。 */
    @DynamicPropertySource
    static void prepare(DynamicPropertyRegistry r) throws Exception {
        var offline = Path.of("../recsys-offline");
        try (var db = PG.createConnection(""); var sql = db.createStatement()) {
            sql.execute(Files.readString(offline.resolve("sql/01_schema.sql")));
            sql.execute(Files.readString(offline.resolve("src/main/resources/db/dataset/V001__dataset.sql")));
            sql.execute(Files.readString(offline.resolve("src/main/resources/db/dataset/V002__vectors.sql")));
            sql.execute(Files.readString(offline.resolve("src/main/resources/db/dataset/V003__recall.sql")));
            sql.execute(Files.readString(Path.of("src/main/resources/db/rank-evidence/V001__rank_evidence.sql")));
        }
        job("dataset-import", "--recsys.offline.movielens-path=" + System.getenv("PROBE_DATA"));
        job("dataset-features", "--scope=local48", "--indexes=cf-idf", "--expected-release=none");
        job("dataset-recall", "--scope=local48", "--bundle-dir=" + System.getenv("PROBE_RECALL_DIR"),
                "--bundle-sha256=" + RecallCohortIT.PIN);
        var active = CACHE.execInContainer("redis-cli", "--raw", "GET", "rec:local48:active");
        assertEquals(0, active.getExitCode());
        var version = FeatureRelease.parse(active.getStdout().trim());
        assertEquals("local48", version.scope());
        try (var db = PG.createConnection(""); var sql = db.createStatement()) {
            assertTrue(sql.executeUpdate("""
                    INSERT INTO item(item_id,title,category,popularity)
                    SELECT m.item_id,m.title,split_part(m.genres,'|',1),count(r.user_id)
                    FROM training_v1.published_movie m LEFT JOIN training_v1.published_rating r USING(dataset_id,item_id)
                    GROUP BY m.item_id,m.title,m.genres
                    """) > 0);
            assertTrue(sql.executeUpdate("""
                    INSERT INTO user_behavior(user_id,item_id,action,value,ts)
                    SELECT user_id,item_id,'RATING',rating,to_timestamp(event_seconds)
                    FROM training_v1.published_rating WHERE user_id <= 20
                    """) > 0);
        }
        if (Boolean.getBoolean("probe.delayed")) {
            r.add("recsys.behavior.recent-click-scope", () -> "local48");
        }
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("PG_HOST", PG::getHost);
        r.add("PG_PORT", () -> PG.getMappedPort(5432).toString());
        r.add("PG_DB", PG::getDatabaseName);
        r.add("PG_USER", PG::getUsername);
        r.add("PG_PASSWORD", PG::getPassword);
        r.add("spring.data.redis.host", CACHE::getHost);
        r.add("spring.data.redis.port", () -> CACHE.getMappedPort(6379));
        r.add("recsys.rank.onnx-bundle-dir", () -> System.getenv("PROBE_BUNDLE"));
        r.add("recsys.rank.onnx-bundle-sha256", () -> System.getenv("PROBE_MANIFEST"));
        r.add("recsys.feature.release", version::id);
        r.add("recsys.recall-bundle.warmup", () -> Boolean.getBoolean("probe.warmup"));
        r.add("recsys.recall-bundle.enabled", () -> true);
        r.add("recsys.recall-bundle.directory", () -> System.getenv("PROBE_RECALL_DIR"));
        r.add("recsys.recall-bundle.sha256", () -> RecallCohortIT.PIN);
    }

    private static void job(String name, String... extra) throws Exception {
        var args = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                "-Xmx1200m", "-XX:ActiveProcessorCount=3", "-jar", System.getenv("BATCH2_OFFLINE_JAR"),
                "--job=" + name, "--dataset-id=" + System.getenv("PROBE_DATA_ID"),
                "--cutoff-seconds=" + System.getenv("PROBE_CUTOFF")));
        args.addAll(List.of(extra));
        var pb = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(directory.resolve(name+".log").toFile());
        var env = pb.environment();
        env.clear();
        env.put("DATASET_JDBC_URL", PG.getJdbcUrl());
        env.put("DATASET_DB_USER", PG.getUsername());
        env.put("DATASET_DB_PASSWORD", PG.getPassword());
        env.put("DATASET_REDIS_HOST", CACHE.getHost());
        env.put("DATASET_REDIS_PORT", CACHE.getMappedPort(6379).toString());
        var child = pb.start();
        try {
            assertTrue(child.waitFor(300, TimeUnit.SECONDS), name);
            assertEquals(0, child.exitValue(), name);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    @Test void verifyDelivery() throws Exception {
        queries.install(factories.get("sqlSessionFactory"));
        queries.install(factories.get("derivedSqlSessionFactory"));
        var users = jdbc.queryForList("""
                SELECT user_id FROM user_behavior WHERE action='RATING' AND value>=4
                GROUP BY user_id HAVING count(*)>=5 ORDER BY user_id
                """, Long.class).stream().filter(id -> "onnx".equals(experiments.assign(id,"feed").rankStrategy()))
                .filter(id -> experiments.assign(id,"feed").recallChannels().contains(
                        com.recsys.common.recall.RecallChannel.TIGER))
                .limit(2).toList();
        assertEquals(2, users.size());
        var ids = new HashSet<String>();
        var traces = new HashSet<String>();
        boolean feedback = Boolean.getBoolean("probe.feedback");
        boolean kafka = Boolean.getBoolean("probe.kafka");
        boolean delayed = Boolean.getBoolean("probe.delayed");
        if (delayed) assertTrue(kafka);
        int requests = delayed ? 5 : 3;
        if (kafka) {
            assertTrue(feedback);
            assertInstanceOf(com.recsys.recengine.filter.ReplicaSeenItemsSource.class, source);
            try (var db = PG.createConnection("")) {
                DeliveryOutboxProbe.migrate(db);
            }
            // 只预装两个评分用户的既有历史，首屏之后的点击必须由 LIVE 消费者写入。
            for (long user : users) {
                var history = jdbc.queryForList("SELECT item_id FROM user_behavior WHERE user_id=? AND action='RATING'",
                        Long.class, user);
                assertEquals(history.size(), redis.opsForSet().add(RedisKeys.seenItems(user),
                        history.stream().map(String::valueOf).toArray(String[]::new)).intValue());
                assertEquals(new HashSet<>(history), source.seenItems(user));
            }
        }
        try (var live = kafka ? new GatewayLiveProbe(PG, CACHE, delayed) : null;
             var host = feedback ? new GatewayFeedbackHost(directory, live) : null) {
            RecallGatewayProbe.withGateway(Path.of(System.getProperty("probe.gateway")).toRealPath(), directory, port,
                feedback ? host.settings() : java.util.Map.of(), (edge, client, target, startup) -> {
            RecommendResponse previous = null;
            for (long user : feedback ? List.of(users.getFirst(), users.getFirst(), users.getLast())
                    : List.of(users.getFirst(), users.getLast(), users.getFirst())) {
                RecommendResponse page;
                if (feedback && previous != null && user == previous.userId()) {
                    var clicked = previous.items().getFirst();
                    var history = kafka ? source.seenItems(user) : java.util.Set.<Long>of();
                    assertFalse(history.contains(clicked.itemId()));
                    // 浏览器直接请求刷新页，延迟消费模式要等两次 HTTP 观察完毕再计入。
                    if (!delayed) queries.nextPage();
                    page = host.clickAndRefresh(target, previous, json, kafka ? () -> {
                        if (delayed) {
                            // 点击 HTTP 已受理。首个请求不等消息发布，第二个请求有明确的 Kafka 积压证据。
                            long observed = System.nanoTime();
                            var immediate = observeRefresh(client, target, user, clicked.itemId(), "accepted");
                            assertEquals(java.util.Set.of(clicked.itemId()), source.recentClicks(user).orElseThrow());
                            assertTrue(source.recentClicks(users.getLast()).orElseThrow().isEmpty());
                            DeliveryOutboxProbe.verify(jdbc, clicked.exposureId());
                            live.verifyBacklog();
                            assertEquals(history, source.seenItems(user));
                            var queued = observeRefresh(client, target, user, clicked.itemId(), "queued");
                            live.verifyBacklog();
                            assertEquals(history, source.seenItems(user));
                            // 主动去掉临时提示，恢复后的结果必须来自真正的 LIVE 投影。
                            assertTrue(redis.delete(RedisKeys.recentClicks("local48", user)));
                            long resume = System.nanoTime();
                            live.startConsumer();
                            // 首次读到点击和 Kafka 提交位点是两个时刻，分别观察。
                            while (!source.seenItems(user).contains(clicked.itemId())) {
                                assertTrue(System.nanoTime() - resume < TimeUnit.SECONDS.toNanos(20), "副本未出现点击");
                                Thread.sleep(10);
                            }
                            long visible = System.nanoTime();
                            System.out.printf("GATEWAY_LAG observedToVisibleMs=%d resumeToVisibleMs=%d%n",
                                    TimeUnit.NANOSECONDS.toMillis(visible - observed),
                                    TimeUnit.NANOSECONDS.toMillis(visible - resume));
                            verifyPage(user, immediate, traces, ids);
                            verifyPage(user, queued, traces, ids);
                            queries.nextPage();
                        }
                        live.confirm(user, clicked.itemId(), clicked.exposureId(), history.size());
                        assertTrue(source.seenItems(user).contains(clicked.itemId()));
                    } : null);
                    if (delayed) assertTrue(source.recentClicks(user).orElseThrow().isEmpty(), "重试不能延长提示");
                    if (kafka) live.verifyRetry(DeliveryOutboxProbe.verify(jdbc, clicked.exposureId()));
                    assertTrue(page.items().stream().noneMatch(item -> item.itemId() == clicked.itemId()));
                    // 两次同号提交只产生一条点击，且分桶必须由服务端按本次曝光归因。
                    assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM user_behavior WHERE action='CLICK'", Integer.class));
                    assertEquals(1, jdbc.queryForObject("""
                            SELECT count(*) FROM user_behavior WHERE action='CLICK' AND user_id=? AND item_id=?
                            AND exposure_id=? AND bucket=? AND scene='feed'
                            """, Integer.class, user, clicked.itemId(), clicked.exposureId(),
                            experiments.assign(user,"feed").bucketTag()));
                } else {
                    page = recommend(client, target, user);
                }
                previous = page;
                verifyPage(user, page, traces, ids);
            }
        });
        }
        assertEquals(requests, queries.report(), "召回探针页数");
        // 只有实际返回候选才视为模型参与；单凭装载成功或落入实验桶不足以证明执行。
        for (String channel : List.of("TWO_TOWER", "MULTI_INTEREST", "TIGER", "GRAPH")) {
            var outcomes = new java.util.TreeMap<String, Long>();
            for (var counter : metrics.find("recsys.recall.channel").tag("channel",channel).counters()) {
                if (counter.count() > 0) {
                    outcomes.merge(counter.getId().getTag("outcome"), (long) counter.count(), Long::sum);
                }
            }
            System.out.printf("GATEWAY channel=%s outcomes=%s requests=%d%n", channel, outcomes, requests);
            assertEquals((long) requests, outcomes.values().stream().mapToLong(Long::longValue).sum(), channel);
            assertTrue(outcomes.getOrDefault("results",0L) > 0, channel);
        }
        assertEquals(3 * requests, ids.size());
        assertEquals(3 * requests, jdbc.queryForObject("SELECT count(*) FROM user_behavior WHERE action='IMPRESSION'",Integer.class));
        assertEquals(3 * requests, jdbc.queryForObject("SELECT count(*) FROM rank_delivery_evidence",Integer.class));
        // 请求结束后再做查询对照，避免提前预热。
        LocalIndexesIT.assertTigerPrefixes(published);
        LocalIndexesIT.assertMindBatchMatchesSeparateQueries(published);
    }

    private RecommendResponse recommend(HttpClient client, int target, long user) throws Exception {
        queries.nextPage();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+target+
                "/api/recommend?userId="+user+"&size=3")).timeout(Duration.ofSeconds(15)).GET().build();
        var http = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, http.statusCode());
        return json.readValue(http.body(), RecommendResponse.class);
    }

    /** 消费前两次刷新都不能重复点击物品，另行检查提示和副本，避免仅依赖排名变化。 */
    private RecommendResponse observeRefresh(HttpClient client, int target, long user, long item, String phase)
            throws Exception {
        long start = System.nanoTime();
        var page = recommend(client, target, user);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        boolean repeated = page.items().stream().anyMatch(candidate -> candidate.itemId() == item);
        System.out.printf("GATEWAY_LAG phase=%s repeated=%s requestMs=%d%n", phase, repeated, elapsed);
        assertFalse(repeated, phase);
        return page;
    }

    /** 包括消费前请求在内，每页都要核对曝光归因和实际排序交付。 */
    private void verifyPage(long user, RecommendResponse page, HashSet<String> traces, HashSet<String> ids)
            throws Exception {
        assertEquals(user, page.userId());
        assertEquals(3, page.items().size());
        assertNull(page.explain());
        assertFalse(page.traceId().isBlank());
        assertTrue(traces.add(page.traceId()));
        var bucket = experiments.assign(user,"feed").bucketTag();
        var seen = new HashSet<Long>();
        for (int i=0; i<3; i++) {
            var item = page.items().get(i);
            assertTrue(seen.add(item.itemId()));
            assertTrue(Double.isFinite(item.score()));
            assertFalse(item.recallFrom().isEmpty());
            assertTrue(ids.add(item.exposureId()));
            assertEquals(0, jdbc.queryForObject("""
                    SELECT count(*) FROM training_v1.published_rating WHERE user_id=? AND item_id=?
                    """, Integer.class, user, item.itemId()));
            var key = RedisKeys.exposure(item.exposureId());
            assertEquals(new ExposureAttribution(user,item.itemId(),bucket).encode(),redis.opsForValue().get(key));
            assertTrue(redis.getExpire(key)>0);
            // 归因在响应前可用，数据库批量落库异步完成。
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (jdbc.queryForObject("SELECT count(*) FROM rank_delivery_evidence WHERE exposure_id=?",
                    Integer.class,item.exposureId()) == 0 && System.nanoTime()<limit) Thread.sleep(50);
            assertEquals(1,jdbc.queryForObject("""
                    SELECT count(*) FROM user_behavior b JOIN rank_delivery_evidence e USING(exposure_id)
                    WHERE b.exposure_id=? AND user_id=? AND item_id=? AND position=? AND bucket=?
                    AND action='IMPRESSION' AND scene='feed' AND requested='onnx' AND served='onnx'
                    AND reason='ok' AND artifact=?
                    """,Integer.class,item.exposureId(),user,item.itemId(),i+1,bucket,System.getenv("PROBE_MODEL")));
        }
    }
}
