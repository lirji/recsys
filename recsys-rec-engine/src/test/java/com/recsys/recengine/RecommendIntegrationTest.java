package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 核心在线链路集成测试(E2)—— 用真实 pgvector + redis 容器,端到端验证
 * {@code /api/recommend} 的 召回→粗排→精排→重排 漏斗跑通,且降级路径(HOT 兜底、已看过滤)有效。
 *
 * <p>是"部署即崩溃"防线的第二道(第一道是 E1 编码器契约测试):契约测试保证特征逐位一致,
 * 本测试保证整条编排在真实存储上不抛异常、返回合法有序结果。
 *
 * <p>关键设计:
 * <ul>
 *   <li>schema 用仓库真实 {@code recsys-offline/sql/01_schema.sql} 在容器 init 阶段(psql,正确处理
 *       {@code CREATE EXTENSION vector} 与 dollar-quoted 块)应用 —— 不复制 schema,避免漂移;</li>
 *   <li>只种 item(带 popularity),学习型召回路(缺 job 产出表)各自 safeRecall 降级为空,
 *       HOT 直接查库 popularity 兜底 —— 正是"永不空手"契约;</li>
 *   <li>rank 用 v1 规则,不依赖 ONNX;广告 ShardingSphere 数据源是懒连接且 /api/recommend 不碰广告表,
 *       故不需要 ds_0/ds_1。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
// disabledWithoutDocker:无可用 Docker 的机器(或 CI 未装 Docker)自动跳过而非让 `mvn install` 失败;
// CI(标准 Docker)与本地(装了 Docker)照常运行。
@Testcontainers(disabledWithoutDocker = true)
class RecommendIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("recsys").withUsername("recsys").withPassword("recsys")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(
                            Paths.get("..", "recsys-offline", "sql", "01_schema.sql")
                                    .toAbsolutePath().normalize().toString()),
                    "/docker-entrypoint-initdb.d/01_schema.sql");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static final String SECRET = java.util.UUID.randomUUID().toString();

    @org.springframework.boot.test.mock.mockito.MockBean
    com.lrj.authz.protocol.AuthzEngine authz;

    /** 沿用真实内部认证和对象校验，只有隔离测试的操作员可调用种子请求。 */
    org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder authorizedGet(String path) {
        return get(path).header("X-Internal-Auth", com.recsys.platform.security.InternalToken.mint(
                "operator", "ADMIN", "edge", 60, java.time.Instant.now().getEpochSecond(), SECRET));
    }

    @Test void anonymousOrdinaryAndRevokedUsersCannotReadSeed() throws Exception {
        mockMvc.perform(get("/api/recommend?userId=1")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/recommend?userId=1").header("X-Internal-Auth",
                com.recsys.platform.security.InternalToken.mint("operator", "USER", "edge", 60,
                        java.time.Instant.now().getEpochSecond(), SECRET))).andExpect(status().isForbidden());
        org.mockito.Mockito.reset(authz);
        mockMvc.perform(authorizedGet("/api/recommend?userId=1")).andExpect(status().isForbidden());
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("recsys.security.internal-secret", () -> SECRET);
        r.add("recsys.integration.scope", () -> "recommend-integration");
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        // AdShardingConfig 的 ad/derived 读模型数据源也必须指向本测试容器，
        // 否则集成测试会悄悄连接 localhost:5432，只验证到 fail-soft 而非真实存储链路。
        r.add("PG_HOST", POSTGRES::getHost);
        r.add("PG_PORT", () -> String.valueOf(POSTGRES.getMappedPort(5432)));
        r.add("PG_DB", POSTGRES::getDatabaseName);
        r.add("PG_USER", POSTGRES::getUsername);
        r.add("PG_PASSWORD", POSTGRES::getPassword);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("recsys.rank.strategy", () -> "v1");     // 规则排序,不依赖 ONNX
        r.add("recsys.query.llm.enabled", () -> "false"); // 关掉 LLM query 理解
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    JdbcTemplate jdbc;

    // 查询回归只访问本地测试数据，禁止请求真实向量服务。
    @org.springframework.boot.test.mock.mockito.MockBean
    com.recsys.common.embedding.EmbeddingClient embedding;

    // 普通 Feed 的缓存对照会读广告目录。分片驱动只读进程环境，不能让其访问默认机器端口。
    @org.springframework.boot.test.mock.mockito.MockBean
    com.recsys.ad.persistence.mapper.sharded.AdCatalogMapper adCatalog;

    @Autowired io.micrometer.core.instrument.MeterRegistry metrics;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;

    private static final int SEEDED = 12;

    @BeforeEach
    void seed() {
        for (String action : List.of("deliver", "diagnose", "override")) {
            org.mockito.Mockito.when(authz.check(org.mockito.Mockito.any(), org.mockito.Mockito.eq(action),
                    org.mockito.Mockito.any(), org.mockito.Mockito.any())).thenReturn(true);
        }
        jdbc.execute("TRUNCATE item, item_embedding, app_user, user_behavior, user_embedding "
                + "RESTART IDENTITY CASCADE");
        String[] cats = {"Action", "Drama", "Comedy", "SciFi"};
        List<Object[]> rows = new ArrayList<>();
        for (int i = 1; i <= SEEDED; i++) {
            rows.add(new Object[]{i, "Movie " + i, cats[i % cats.length], (double) (SEEDED - i + 1)});
        }
        jdbc.batchUpdate("INSERT INTO item(item_id,title,category,popularity) VALUES (?,?,?,?)", rows);

        // 用户 1:有画像 + 点击过 item 1、2(CLICK 属"已看",应被过滤出结果)
        jdbc.update("INSERT INTO app_user(user_id,profile) VALUES (1, ?::jsonb)",
                "{\"categories\":[\"Action\"]}");
        jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (1,1,'CLICK',1)");
        jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (1,2,'CLICK',1)");
    }

    @Test
    void recommend_returnsNonEmptyDedupedResults_andFiltersSeen() throws Exception {
        RecommendResponse resp = recommend(1L, 8);

        assertThat(resp.items()).as("核心漏斗应产出非空结果").isNotEmpty();
        assertThat(resp.items().size()).isLessThanOrEqualTo(8);

        List<Long> ids = resp.items().stream().map(RecommendItem::itemId).toList();
        assertThat(ids).as("合并去重后无重复 itemId").doesNotHaveDuplicates();
        assertThat(ids).as("结果都来自已灌入的 item").allMatch(id -> id >= 1 && id <= SEEDED);
        assertThat(ids).as("已看(CLICK)物品被过滤").doesNotContain(1L, 2L);
        assertThat(resp.items()).allMatch(it -> Double.isFinite(it.score()));
        assertThat(resp.items()).allMatch(it -> it.exposureId() != null && !it.exposureId().isBlank());
        assertThat(resp.items()).extracting(RecommendItem::exposureId).doesNotHaveDuplicates();
        assertThat(resp.traceId()).as("链路应带 traceId 供样本回流").isNotBlank();
    }

    @Test
    void visibleClickInvalidatesCachedAndLateWrittenPage() throws Exception {
        long user = 998873L;
        var first = recommend(user, 5);
        String key = com.recsys.common.constant.RedisKeys.recommendResult(user, "feed", 5, null);
        String old = redis.opsForValue().get(key);
        assertThat(old).isNotBlank();
        long clicked = first.items().getFirst().itemId();
        jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (?,?,'CLICK',1)", user, clicked);
        for (int i = 0; i < 2; i++) {
            if (i == 1) redis.opsForValue().set(key, old, java.time.Duration.ofSeconds(300));
            var refreshed = recommend(user, 5);
            assertThat(refreshed.items()).hasSize(5).extracting(RecommendItem::itemId).doesNotContain(clicked);
        }
    }

    @Autowired RecEngineProperties engineSettings;

    /** 源端已看一旦可读，首次命中、半程、即将到期、过期和迟写都不能让被点物品重回新页。 */
    @Test void boundedCandidateCheckAgainstRealDbAndLateRedisWrites() throws Exception {
        long user=998875L;
        var settings=engineSettings.getCache();
        boolean enabled=settings.isCandidateChecks();
        settings.setCandidateChecks(true);
        try {
            var first=recommend(user,5);
            String key=com.recsys.common.constant.RedisKeys.recommendResult(user,"feed",5,null);
            String old=redis.opsForValue().get(key);
            assertThat(old).isNotBlank();
            long clicked=first.items().getFirst().itemId();
            jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (?,?,'IMPRESSION',1)",user,clicked);
            assertThat(recommend(user,5).items()).extracting(RecommendItem::itemId).contains(clicked);
            jdbc.update("INSERT INTO user_behavior(user_id,item_id,action,value) VALUES (?,?,'CLICK',1),(?,?,'CLICK',1)",
                    user,clicked,user,clicked);
            long begin=System.nanoTime();
            for(int ttl:new int[]{300,150,1,0,300}) {
                if(ttl>0) redis.opsForValue().set(key,old,java.time.Duration.ofSeconds(ttl));
                else redis.delete(key);
                var fresh=recommend(user,5);
                assertThat(fresh.items()).hasSize(5).extracting(RecommendItem::itemId).doesNotContain(clicked);
                if(ttl==300) {
                    if(begin>0) System.out.println("FEEDBACK_FIRST_DB changed_us="+(System.nanoTime()-begin)/1000);
                    begin=0;
                }
            }
        } finally { settings.setCandidateChecks(enabled); }
    }

    @Test
    void cacheHitCreatesFreshDeliveryExposureIds() throws Exception {
        RecommendResponse first = recommend(999_998L, 5);
        assertThat(first.items()).hasSize(5);
        String key = com.recsys.common.constant.RedisKeys.recommendResult(999_998L,"feed",5,null);
        assertThat(redis.getExpire(key)).isBetween(1L,300L);
        var hits = metrics.counter("recsys.recommend.cache","result","hit");
        double before = hits.count();
        RecommendResponse cached = recommend(999_998L, 5);

        assertThat(hits.count()).isEqualTo(before+1);
        assertThat(cached.items()).extracting(RecommendItem::itemId)
                .containsExactlyElementsOf(first.items().stream().map(RecommendItem::itemId).toList());
        assertThat(cached.items()).extracting(RecommendItem::exposureId)
                .doesNotContainAnyElementsOf(first.items().stream().map(RecommendItem::exposureId).toList());
        assertThat(cached.traceId()).isNotEqualTo(first.traceId());
    }

    @Test
    void brandNewUser_stillNonEmpty_viaHotFallback() throws Exception {
        // 全新用户 + 空 redis:所有学习型召回路为空,仅 HOT 查库 popularity 兜底 → 仍非空(永不空手)
        RecommendResponse resp = recommend(999_999L, 5);
        assertThat(resp.items()).as("HOT 兜底保证冷用户也非空").isNotEmpty();
        assertThat(resp.items().size()).isLessThanOrEqualTo(5);
    }

    @Test
    void distinctResultSizesDoNotReuseEachOther() throws Exception {
        for (int n : new int[]{10,3,10,3}) assertThat(recommend(880001L,n).items()).hasSize(n);
        for (int n : new int[]{3,10,3}) assertThat(recommend(880002L,n).items()).hasSize(n);
    }

    @Test void defaultAndUnsupportedSizes() throws Exception {
        assertThat(recommend(880003L,0).items()).hasSize(10);
        assertThat(recommend(880003L,-1).items()).hasSize(10);
        assertThat(recommend(880003L,4).items()).hasSize(4);
        assertThat(redis.hasKey(com.recsys.common.constant.RedisKeys.recommendResult(880003L,"feed",4,null))).isFalse();
    }

    @Test void queryCannotPopulateOrdinaryKey() throws Exception {
        for (String route : List.of("/api/search","/api/recommend","/api/feed")) {
            mockMvc.perform(authorizedGet(route).param("userId","887766").param("q","Movie").param("scene","search")
                    .param("size","3")).andExpect(status().isOk());
            assertThat(redis.hasKey(com.recsys.common.constant.RedisKeys.recommendResult(887766,"search",3,null))).isFalse();
        }
    }

    /** 走真实 MVC 绑定与业务编排。普通请求先证明探针能观察到签发和异步提交。 */
    @Test void legacyDiagnosticsNeverIssueOrAttributeDeliveries() throws Exception {
        long user = 887767L;
        var control = recommend(user, 5);
        assertThat(control.items()).hasSize(5);
        String key = com.recsys.common.constant.RedisKeys.recommendResult(user,"feed",5,null);
        String page = redis.opsForValue().get(key);
        assertThat(page).isNotBlank();
        long end = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        while (impressions(user) != 5 && System.nanoTime() < end) Thread.sleep(10);
        assertThat(impressions(user)).isEqualTo(5);
        var before = countMetric("recsys.exposure");
        var executions = countMetric("recsys.rank");
        var keys = redis.keys("*");
        org.mockito.Mockito.clearInvocations(embedding, adCatalog);
        mockMvc.perform(authorizedGet("/api/recommend?userId=887767&recallChannels=SEMANTIC"))
                .andExpect(status().isServiceUnavailable());
        List<RecommendItem> previews = new ArrayList<>();
        for (String route : List.of("recommend?explain=true","recommend?rankStrategy=onnx",
                "recommend?recallChannels=HOT","recommend?rerankStrategy=v1&explain=true",
                "search?q=Movie&explain=true")) {
            String json = mockMvc.perform(authorizedGet("/api/" + route).param("userId", Long.toString(user))
                            .param("size", "5")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            var preview = objectMapper.readValue(json, RecommendResponse.class);
            assertThat(preview.items()).as(route).isNotEmpty();
            if (route.contains("explain=true")) assertThat(preview.explain()).isNotNull();
            previews.addAll(preview.items());
        }
        // 另一次普通请求充当同一单线程落库队列的完成屏障。
        org.mockito.Mockito.verify(embedding,org.mockito.Mockito.never()).embedText(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verifyNoInteractions(adCatalog);
        var delta = countMetric("recsys.exposure") - before;
        assertThat(countMetric("recsys.rank")).isEqualTo(executions);
        var after = redis.keys("*");
        assertThat(redis.opsForValue().get(key)).isEqualTo(page);
        var fence = recommend(887768L,5);
        end = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        while (impressions(887768L) == 0 && System.nanoTime() < end) Thread.sleep(10);
        assertThat(impressions(887768L)).isEqualTo(fence.items().size());
        assertThat(List.of(delta, impressions(user)-5, after.size()-keys.size(),
                previews.stream().filter(i -> i.exposureId()!=null).count()))
                .as("诊断增量 [曝光计数, 行为, Redis 键, 签发]").containsExactly(0d, 0, 0, 0L);
        assertThat(after).isEqualTo(keys);
    }

    private int impressions(long user) {
        return jdbc.queryForObject("SELECT count(*) FROM user_behavior WHERE user_id=?", Integer.class, user);
    }

    private double countMetric(String metric) {
        return metrics.find(metric).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    RecommendResponse recommend(long userId, int size) throws Exception {
        String json = mockMvc.perform(authorizedGet("/api/recommend")
                        .param("userId", String.valueOf(userId))
                        .param("size", String.valueOf(size)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readValue(json, RecommendResponse.class);
    }
}
