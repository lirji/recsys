package com.recsys.recall;

import com.recsys.common.recall.RecallContext;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import com.recsys.recall.channel.DbUserProfileReader;
import com.recsys.recall.channel.I2iRecaller;
import com.recsys.recall.channel.RecentPositiveItemsSource;
import com.recsys.recall.channel.SwingRecaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 以真实行为事实区分种子排序和模型时间序列，防止迁移时合并了不同语义。 */
@Testcontainers
class RecallInputsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private JdbcTemplate jdbc;
    private RecallInputMapper mapper;
    private ObjectProvider<StringRedisTemplate> noRedis;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        mapper = new SqlSessionTemplate(SpringSqlSessions.create(jdbc.getDataSource(),
                "classpath*:mapper/recall/primary/**/*.xml")).getMapper(RecallInputMapper.class);
        noRedis = mock(ObjectProvider.class);
        jdbc.execute("""
                DROP TABLE IF EXISTS user_behavior;
                CREATE TABLE user_behavior (user_id BIGINT, item_id BIGINT, action TEXT, value DOUBLE PRECISION, ts TIMESTAMPTZ);
                COMMENT ON TABLE user_behavior IS '召回输入契约测试独占表';
                COMMENT ON COLUMN user_behavior.user_id IS '用户标识';
                COMMENT ON COLUMN user_behavior.item_id IS '物品标识';
                COMMENT ON COLUMN user_behavior.action IS '行为类型';
                COMMENT ON COLUMN user_behavior.value IS '评分';
                COMMENT ON COLUMN user_behavior.ts IS '事件时间';
                CREATE TABLE IF NOT EXISTS app_user (user_id BIGINT PRIMARY KEY, profile JSONB);
                COMMENT ON TABLE app_user IS '召回画像契约测试独占表';
                COMMENT ON COLUMN app_user.user_id IS '用户标识';
                COMMENT ON COLUMN app_user.profile IS '用户画像';
                TRUNCATE user_behavior, app_user;
                INSERT INTO user_behavior VALUES
                    (7,1,'CLICK',1,'2026-01-01'),(7,2,'RATING',5,'2026-01-02'),
                    (7,3,'RATING',2,'2026-01-03'),(7,1,'LIKE',1,'2026-01-04'),
                    (7,4,'PLAY',1,'2026-01-05'),(7,9,'EXPOSURE',1,'2026-01-06'),
                    (8,99,'CLICK',1,'2026-01-07');
                INSERT INTO app_user VALUES (7,'{"categories":["SciFi","Drama","SciFi",null]}'),
                    (8,'{}'),(9,NULL),(10,'{"categories":42}');
                """);
    }

    @Test
    void sequenceUsesLatestPositiveEventPerItemAndReturnsOldestFirst() {
        BehaviorSequenceSource source = new BehaviorSequenceSource(mapper, noRedis);
        assertThat(source.sequence(7, 50)).containsExactly(2L, 1L, 4L);
        assertThat(source.sequence(7, 2)).containsExactly(1L, 4L);
        assertThat(source.sequence(7, 0)).containsExactly(4L);
        assertThat(source.sequence(999, 10)).isEmpty();
    }

    @Test
    void sharedContractMatchesJavaAndDatabase() throws Exception {
        var file = java.nio.file.Path.of("../contracts/feedback-v2.json");
        var contract = new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile());
        var source = new RecentPositiveItemsSource(mapper, contract.get("version").asText());
        long user = 100;
        for (var row : contract.get("cases")) {
            var action = com.recsys.common.constant.ActionType.valueOf(row.get("action").asText());
            Double value = row.get("value").isNull() ? null : row.get("value").doubleValue();
            double expected = row.get("weight").doubleValue();
            assertThat(com.recsys.common.constant.FeedbackPolicy.interestWeight(action, value)).isEqualTo(expected);
            assertThat(com.recsys.common.constant.FeedbackPolicy.interacted(action)).isEqualTo(row.get("interacted").booleanValue());
            jdbc.update("INSERT INTO user_behavior VALUES(?,1,?,?,now())", ++user, action.name(), value);
            var seeds = source.recentPositiveItems(user, 1);
            assertThat(seeds).hasSize(expected > 0 ? 1 : 0);
            System.out.printf("EVENT3 SQL offset=%d input=%s selected=%s%n", user - 101, row, !seeds.isEmpty());
        }
        assertThat(user).isEqualTo(110);
    }

    /** 专项包使用业务原表的十个字段，SQL 从真实 Mapper 解析，避免测试维护一份副本。 */
    @org.junit.jupiter.api.TestFactory
    List<org.junit.jupiter.api.DynamicTest> fullHistory() {
        String root = System.getProperty("event3.data");
        if (root == null) return List.of();
        return List.of(org.junit.jupiter.api.DynamicTest.dynamicTest("parallel-edge", () -> {
            jdbc.execute("""
                    DROP TABLE user_behavior;
                    CREATE TABLE user_behavior (id bigint PRIMARY KEY, user_id bigint, item_id bigint, action text,
                      value double precision, scene text, bucket text, position int, exposure_id text, ts timestamp);
                    COMMENT ON TABLE user_behavior IS '专项测试独占行为日志';
                    COMMENT ON COLUMN user_behavior.id IS '事件号';
                    COMMENT ON COLUMN user_behavior.user_id IS '用户号';
                    COMMENT ON COLUMN user_behavior.item_id IS '物品号';
                    COMMENT ON COLUMN user_behavior.action IS '动作';
                    COMMENT ON COLUMN user_behavior.value IS '评分或动作值';
                    COMMENT ON COLUMN user_behavior.scene IS '场景';
                    COMMENT ON COLUMN user_behavior.bucket IS '分桶';
                    COMMENT ON COLUMN user_behavior.position IS '位置';
                    COMMENT ON COLUMN user_behavior.exposure_id IS '曝光号';
                    COMMENT ON COLUMN user_behavior.ts IS '事件时刻';
                    CREATE INDEX idx_behavior_user ON user_behavior(user_id, ts);
                    CREATE INDEX idx_behavior_user_action_item ON user_behavior(user_id, action, item_id);
                    """);
            var file = java.nio.file.Path.of(root, "business/user_behavior.csv");
            try (var connection = POSTGRES.createConnection(""); var csv = java.nio.file.Files.newBufferedReader(file)) {
                assertThat(connection.unwrap(org.postgresql.PGConnection.class).getCopyAPI()
                        .copyIn("COPY user_behavior FROM STDIN CSV HEADER", csv)).isEqualTo(36222);
            }
            long user = 72001017;
            jdbc.execute("""
                    UPDATE user_behavior SET ts=ts+((statement_timestamp() AT TIME ZONE 'UTC')-timestamp '2026-12-31 12:00:00');
                    ANALYZE user_behavior;
                    """);
            assertThat(mapper.recentPositiveItems(user, 4)).containsExactly(73000999L, 73000900L, 73000020L, 73000010L);
            assertThat(mapper.recentInterestItems(user, 4)).containsExactly(73000010L, 73000020L);
            assertThat(vectorInterest(user)).containsExactly(73000010L);
            var factory = SpringSqlSessions.create(jdbc.getDataSource(), "classpath*:mapper/recall/primary/**/*.xml");
            var query = factory.getConfiguration().getMappedStatement(RecallInputMapper.class.getName() + ".vectorSignals");
            String sql = query.getBoundSql(java.util.Map.of("user", user, "personal", "personal:")).getSql();
            var plan = jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class, user, "personal:");
            System.out.println("EVENT3 vector plan " + String.join("\n", plan));
            assertThat(String.join("\n", plan)).contains("idx_behavior_user");
        }));
    }

    /** 复现合成用户 72001017。向量只读七天内的事件，整组按数据库时钟平移。 */
    @Test void legacyInterestAndLastActionRemainDistinct() {
        jdbc.execute("""
                ALTER TABLE user_behavior ALTER COLUMN ts TYPE timestamp USING ts AT TIME ZONE 'UTC';
                ALTER TABLE user_behavior ADD COLUMN id bigint, ADD COLUMN exposure_id text;
                COMMENT ON COLUMN user_behavior.id IS '同刻顺序';
                COMMENT ON COLUMN user_behavior.exposure_id IS '原曝光';
                INSERT INTO user_behavior(user_id,item_id,action,value,ts,id) SELECT
                    72001017,item,action,value,(statement_timestamp() AT TIME ZONE 'UTC') - age,id
                FROM (VALUES
                  (35177,73000999,'RATING',1,interval '30 hours'),
                  (35178,73000900,'PLAY',90,interval '29 hours'),
                  (35180,73000020,'RATING',1,interval '9 hours'),
                  (35179,73000020,'LIKE',1,interval '10 hours'),
                  (35181,73000010,'CLICK',1,interval '1 hour')
                ) AS sample(id,item,action,value,age);
                """);
        long user = 72001017;
        assertThat(mapper.recentPositiveItems(user, 4)).containsExactly(73000999L, 73000900L, 73000020L, 73000010L);
        assertThat(mapper.recentInterestItems(user, 4)).containsExactly(73000010L, 73000020L);
        assertThat(mapper.latestPositiveSequence(user, 4)).containsExactly(73000010L, 73000020L, 73000900L);
        assertThat(vectorInterest(user)).containsExactly(73000010L);
        jdbc.execute("""
                INSERT INTO user_behavior(user_id,item_id,action,value,ts,id) VALUES
                  (72001017,30,'RATING',1,statement_timestamp() AT TIME ZONE 'UTC',35183),
                  (72001017,30,'LIKE',1,statement_timestamp() AT TIME ZONE 'UTC',35182),
                  (72001017,40,'LIKE',1,(statement_timestamp() AT TIME ZONE 'UTC') + interval '1 day',35184);
                """);
        assertThat(mapper.recentInterestItems(user, 4)).containsExactly(40L, 30L, 73000010L, 73000020L);
        assertThat(vectorInterest(user)).containsExactly(73000010L);
    }

    private List<Long> vectorInterest(long user) {
        return mapper.vectorSignals(user, "personal:").stream()
                .filter(row -> com.recsys.common.constant.FeedbackPolicy.interestWeight(
                        com.recsys.common.constant.ActionType.valueOf(row.action()), row.value()) > 0)
                .map(RecallInputMapper.Signal::itemId).toList();
    }

    @Test
    void v2SeedsUseStableRecentInterestPrefixes() {
        jdbc.execute("""
                INSERT INTO user_behavior VALUES
                (7,8,'CLICK',1,'2026-01-04'),(7,10,'RATING',3.9,'2026-01-07'),
                (7,6,'RATING',4,'2026-01-07'),(7,5,'RATING',NULL,'2026-01-08'),
                (7,12,'RATING',6,'2026-01-09'),(7,1,'RATING',1,'2026-01-10')
                """);
        var source = new RecentPositiveItemsSource(mapper, "v2");
        assertThat(source.recentPositiveItems(7, 10)).containsExactly(6L, 8L, 1L, 2L);
        assertThat(source.recentPositiveItems(7, 2)).containsExactly(6L, 8L);
        assertThatThrownBy(() -> new RecentPositiveItemsSource(mapper, "typo"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void legacySeedsIncludeAllRatingsAndSortByItemId() {
        RecentPositiveItemsSource source = new RecentPositiveItemsSource(mapper);
        assertThat(source.recentPositiveItems(7, 10)).containsExactly(4L, 3L, 2L, 1L);
        assertThat(source.recentPositiveItems(7, 2)).containsExactly(4L, 3L);
        assertThat(source.recentPositiveItems(7, 0)).isEmpty();
        assertThat(source.recentPositiveItems(999, 10)).isEmpty();
    }

    @Test
    void profilePreservesDuplicatesNullElementsAndFailureFallback() {
        DbUserProfileReader reader = new DbUserProfileReader(mapper);
        assertThat(reader.categories(7)).containsExactly("SciFi", "Drama", "SciFi", null);
        for (long user : List.of(8L, 9L, 10L, 999L)) {
            assertThat(reader.categories(user)).isEmpty();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void i2iAndSwingUseDatabaseSeedsOnlyWhenNotPrefetched() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zsets = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(zsets);
        when(zsets.reverseRangeWithScores(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        RecallProperties props = new RecallProperties();
        props.getQuota().setI2iSeed(2);
        I2iRecaller i2i = new I2iRecaller(new RecentPositiveItemsSource(mapper), redis, props);
        SwingRecaller swing = new SwingRecaller(new RecentPositiveItemsSource(mapper), redis, props);
        RecallContext context = new RecallContext(7, 10, "home");
        i2i.recall(context);
        swing.recall(context);
        verify(zsets).reverseRangeWithScores(eq("i2i:4"), anyLong(), anyLong());
        verify(zsets).reverseRangeWithScores(eq("i2i:3"), anyLong(), anyLong());
        verify(zsets).reverseRangeWithScores(eq("swing:4"), anyLong(), anyLong());
        verify(zsets).reverseRangeWithScores(eq("swing:3"), anyLong(), anyLong());
        clearInvocations(zsets);
        i2i.recall(context.withRecentPositiveItems(List.of()));
        swing.recall(context.withRecentPositiveItems(List.of()));
        verifyNoInteractions(zsets);
    }

    @Test
    void invalidLimitRetainsTheCallerSpecificErrorBoundary() {
        assertThatThrownBy(() -> new RecentPositiveItemsSource(mapper).recentPositiveItems(7, -1))
                .isInstanceOf(DataAccessException.class);
        assertThat(new BehaviorSequenceSource(mapper, noRedis).sequence(7, -1)).containsExactly(4L);
    }
}
