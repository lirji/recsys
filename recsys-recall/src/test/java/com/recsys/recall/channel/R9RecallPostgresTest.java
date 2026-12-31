package com.recsys.recall.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.pgvector.PGvector;
import com.recsys.recall.persistence.mapper.derived.PublishedRecallMapper;
import com.recsys.recall.persistence.model.BeamMatch;
import com.recsys.recall.persistence.mapper.derived.PublishedRecallMapper.Prefix;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.BehaviorSequenceSource;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** R9 真链路：实际 ONNX/schema 与 pgvector PostgreSQL，不以 mock JDBC 代替 ANN。 */
@Testcontainers
class R9RecallPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg16")
            .withDatabaseName("recsys")
            .withUsername("recsys")
            .withPassword("recsys");

    static JdbcTemplate jdbc;
    static RecallInputMapper inputMapper;
    static EmbeddingMapper embeddingMapper;
    static String version;

    @BeforeAll
    static void prepare() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode graphSchema = mapper.readTree(R9RecallPostgresTest.class.getClassLoader()
                .getResourceAsStream("model/lightgcn_schema.json"));
        JsonNode mindSchema = mapper.readTree(R9RecallPostgresTest.class.getClassLoader()
                .getResourceAsStream("model/mind_schema.json"));
        version = graphSchema.path("model_version").asText();
        assertFalse(version.isBlank());
        assertEquals(version, mindSchema.path("model_version").asText(),
                "MIND/LightGCN 必须用共同发布版本");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(ds);
        embeddingMapper = new SqlSessionTemplate(SpringSqlSessions.create(ds,
                "classpath*:mapper/recall/derived/**/*.xml")).getMapper(EmbeddingMapper.class);
        inputMapper = new SqlSessionTemplate(SpringSqlSessions.create(ds,
                "classpath*:mapper/recall/primary/**/*.xml")).getMapper(RecallInputMapper.class);
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("CREATE TABLE graph_user_embedding(" +
                "model_version text NOT NULL,user_id bigint NOT NULL,embedding vector(64) NOT NULL," +
                "PRIMARY KEY(model_version,user_id))");
        jdbc.execute("CREATE TABLE graph_item_embedding(" +
                "model_version text NOT NULL,item_id bigint NOT NULL,embedding vector(64) NOT NULL," +
                "PRIMARY KEY(model_version,item_id))");
        jdbc.execute("CREATE TABLE multi_interest_item_embedding(" +
                "model_version text NOT NULL,item_id bigint NOT NULL,embedding vector(64) NOT NULL," +
                "PRIMARY KEY(model_version,item_id))");
        jdbc.execute("CREATE TABLE user_behavior(" +
                "user_id bigint NOT NULL,item_id bigint NOT NULL,action text NOT NULL," +
                "value double precision,ts timestamp NOT NULL)");
    }

    /** 固定并列向量和嵌套前缀，校验独立限额、输入顺序和未发布隔离。 */
    @Test
    void publishedBatchesPreserveIndividualLimitsAndPublicationBoundary() throws Exception {
        jdbc.execute("""
                CREATE SCHEMA training_v1;
                CREATE VIEW training_v1.recall_release(bundle,published_at) AS
                  VALUES ('active',now()),('pending',NULL);
                CREATE VIEW training_v1.recall_code AS
                  SELECT bundle, n::bigint AS item_id, 1 AS c0, (n%3) AS c1, n AS c2
                  FROM training_v1.recall_release CROSS JOIN generate_series(1,30) n;
                CREATE VIEW training_v1.recall_mind AS
                  SELECT bundle, n::bigint AS item_id,
                         CASE WHEN n=3 THEN '[0,1]'::vector ELSE '[1,0]'::vector END AS embedding
                  FROM training_v1.recall_release CROSS JOIN generate_series(1,3) n;
                """);
        var index = new SqlSessionTemplate(SpringSqlSessions.create(jdbc.getDataSource(),
                "classpath*:mapper/recall/derived/**/*.xml")).getMapper(PublishedRecallMapper.class);
        // 启动探针也必须受发布状态和样本上限约束。
        assertEquals(8, index.sampleCodes("active").size());
        assertTrue(index.sampleCodes("pending").isEmpty());
        assertEquals(3, index.sampleVectors("active", "mind").size());
        assertTrue(index.sampleVectors("pending", "mind").isEmpty());
        var paths = List.of(new Prefix(1,2,29), new Prefix(1,2,-1), new Prefix(2,0,0),
                new Prefix(1,-1,-1), new Prefix(1,2,29));
        var expected = new java.util.ArrayList<BeamMatch>();
        expected.add(new BeamMatch(0, 29));
        for (long id : index.prefix("active", 1, 2, null)) expected.add(new BeamMatch(1, id));
        for (long id = 1; id <= 20; id++) expected.add(new BeamMatch(3, id));
        expected.add(new BeamMatch(4, 29));
        assertEquals(expected, index.prefixBatch("active", paths));
        assertTrue(index.prefixBatch("pending", paths).isEmpty());

        var x = new PGvector(new float[]{1,0});
        var vectors = List.of(x, new PGvector(new float[]{0,1}), x);
        var separate = vectors.stream().flatMap(v -> index.nearest("active", "mind", v, 2).stream()).toList();
        assertEquals(6, separate.size());
        assertEquals(separate, index.nearestMindBatch("active", vectors, 2));
        assertTrue(index.nearestMindBatch("pending", vectors, 2).isEmpty());
    }

    @Test
    void lightGcnUserVectorRunsVersionMatchedAnn() {
        jdbc.update("INSERT INTO graph_user_embedding VALUES(?,?,?::vector)", version, 7L, basis(0));
        jdbc.update("INSERT INTO graph_item_embedding VALUES(?,?,?::vector)", version, 101L, basis(0));
        jdbc.update("INSERT INTO graph_item_embedding VALUES(?,?,?::vector)", version, 102L, basis(1));

        RecallProperties props = new RecallProperties();
        GraphRecaller recaller = new GraphRecaller(embeddingMapper, props);
        recaller.load();
        assertTrue(recaller.isReady());

        List<RecallItem> items = recaller.recall(new RecallContext(
                7L, 10, "home", List.of(RecallChannel.GRAPH), Map.of()));

        assertEquals(2, items.size());
        assertEquals(101L, items.getFirst().itemId());
        assertEquals(RecallChannel.GRAPH, items.getFirst().channel());
        assertTrue(items.getFirst().recallScore() > items.get(1).recallScore());
    }

    @Test
    void mindOnnxInterestsRunFourAnnQueriesAndMergeItems() {
        for (int i = 0; i < 8; i++) {
            jdbc.update("INSERT INTO multi_interest_item_embedding VALUES(?,?,?::vector)",
                    version, 200L + i, basis(i));
        }
        jdbc.update("INSERT INTO user_behavior VALUES(9,1,'CLICK',1,'2026-08-01 00:00:00')");
        jdbc.update("INSERT INTO user_behavior VALUES(9,2,'RATING',5,'2026-08-02 00:00:00')");
        jdbc.update("INSERT INTO user_behavior VALUES(9,3,'RATING',2,'2026-08-03 00:00:00')");
        jdbc.update("INSERT INTO user_behavior VALUES(9,1,'LIKE',1,'2026-08-04 00:00:00')");
        jdbc.update("INSERT INTO user_behavior VALUES(9,3,'PLAY',1,'2026-08-05 00:00:00')");
        @SuppressWarnings("unchecked")
        ObjectProvider<StringRedisTemplate> redis = mock(ObjectProvider.class);
        when(redis.getIfAvailable()).thenReturn(null);
        List<Long> sequence = new BehaviorSequenceSource(inputMapper, redis).sequence(9L, 50);
        assertEquals(List.of(2L, 1L, 3L), sequence,
                "DB 序列应过滤弱反馈、按 item 最后正反馈去重并返回 oldest→newest");
        RecallProperties props = new RecallProperties();
        props.getMultiInterest().setPerInterestLimit(3);
        // 独立工作树不含被忽略的权重。批次运行器先核对固定摘要，再传入只读文件。
        String frozen=System.getProperty("batch2.mind");
        if(frozen!=null) props.getMultiInterest().setModelPath(frozen);
        MultiInterestRecaller recaller = new MultiInterestRecaller(embeddingMapper, props);
        recaller.load();
        Assumptions.assumeTrue(recaller.isReady(),
                "需先运行 train_mind.py 生成被 gitignore 的 mind_user.onnx");

        List<RecallItem> items = recaller.recall(new RecallContext(
                9L, 10, "home", List.of(RecallChannel.MULTI_INTEREST), Map.of())
                .withBehaviorSequence(sequence));

        assertFalse(items.isEmpty());
        assertTrue(items.size() <= 8, "四路 ANN 合并后必须按 item 去重");
        assertTrue(items.stream().allMatch(i -> i.channel() == RecallChannel.MULTI_INTEREST));
        assertEquals(items.size(), items.stream().map(RecallItem::itemId).distinct().count());
    }

    private static String basis(int index) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < 64; i++) {
            if (i > 0) out.append(',');
            out.append(i == index ? "1" : "0");
        }
        return out.append(']').toString();
    }
}
