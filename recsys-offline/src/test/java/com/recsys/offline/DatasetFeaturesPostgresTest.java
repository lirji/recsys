package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.recall.RecallContext;
import com.recsys.feature.RedisFeatureService;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.HotRecaller;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** 独占 PG 和 Redis 验证数据发布、时间切分、版本竞争和实际线上读取器。 */
@Testcontainers
class DatasetFeaturesPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @TempDir Path directory;
    private StringRedisTemplate redis;
    private LettuceConnectionFactory factory;
    private String id;

    @BeforeEach void prepare() throws Exception {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(source);
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        Files.writeString(directory.resolve("movies.csv"), "movieId,title,genres\n1,A,Drama|Comedy\n2,B,Comedy\n3,C,Family\n");
        var rows = new StringBuilder("userId,movieId,rating,timestamp\n1,1,5,200\n1,2,1,100\n2,1,4,200\n2,3,5,201\n");
        for (int i = 3; i < 140; i++) rows.append(i).append(",2,2,120\n");
        Files.writeString(directory.resolve("ratings.csv"), rows);
        var check = new DatasetPreflightJob(directory.toString());
        id = check.inspect(201).digest();
        new DatasetImportJob(check, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()).run(
                new DefaultApplicationArguments("--dataset-id=" + id, "--cutoff-seconds=201"));
    }

    @AfterEach void stop() { factory.destroy(); }

    private void build(String expected, int cutoff) throws Exception {
        OfflineApplication.main(new String[]{"--job=dataset-features", "--scope=demo", "--expected-release=" + expected,
                "--dataset-id=" + id, "--cutoff-seconds=" + cutoff, "--DATASET_JDBC_URL=" + PG.getJdbcUrl(),
                "--DATASET_DB_USER=" + PG.getUsername(), "--DATASET_DB_PASSWORD=" + PG.getPassword(),
                "--DATASET_REDIS_HOST=" + REDIS.getHost(), "--DATASET_REDIS_PORT=" + REDIS.getMappedPort(6379)});
    }

    @Test void publishAndPinWithoutLeakingFutureOrLegacyValues() throws Exception {
        var reader = new RedisFeatureService(redis);
        var hot = new HotRecaller(redis, null, new RecallProperties());
        try {
            reader.writeItemFeatures(1, Map.of("legacy", 1.0));
            redis.opsForZSet().add(RedisKeys.RT_HOT_RECALL, "999", 500);
            build("none", 200);
            String pointer = "rec:demo:active";
            var first = FeatureRelease.parse(redis.opsForValue().get(pointer));
            assertTrue(redis.opsForValue().get(first.manifest()).startsWith("v2|" + id + "|200|140|2|139|1|"));
            assertTrue(redis.getExpire(first.prefix() + RedisKeys.userFeature(139)) > 0);
            assertThrows(IllegalStateException.class, () -> reader.bindRelease(first.id(), "legacy"));
            reader.bindRelease(first.id(), "v2");
            hot.bindRelease(first.id(), "v2");
            assertEquals(4.5, reader.itemFeatures(1).get("item_avg_rating"));
            assertEquals(0.5, reader.itemFeatures(1).get("item_rating_std"));
            assertEquals(3.0, reader.userFeatures(1).get("user_avg_rating"));
            assertEquals(5.0, reader.userFeatures(1).get("catavg:Drama"));
            assertEquals(0.5, reader.userFeatures(1).get("catratio:Comedy"));
            assertEquals(2.0, reader.userFeatures(139).get("user_avg_rating"));
            var batch = reader.itemFeatures(List.of(1L, 2L, 3L));
            assertEquals(reader.itemFeatures(1), batch.get(1L));
            assertNotEquals(batch.get(1L), batch.get(2L));
            assertTrue(batch.get(3L).isEmpty());
            assertEquals(9.0, redis.opsForZSet().score(first.prefix() + RedisKeys.HOT_RECALL, "1"));
            assertEquals(1L, hot.recall(new RecallContext(1, 5, "feed")).getFirst().itemId());
            assertEquals("1.0", redis.opsForHash().get(RedisKeys.itemFeature(1), "legacy"));
            var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                    REDIS.getHost(), REDIS.getMappedPort(6379), "");
            for (String cutoff : List.of("100", "201")) {
                assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments(
                        "--dataset-id=" + id, "--scope=demo", "--expected-release=none", "--cutoff-seconds=" + cutoff)));
                assertEquals(first.id(), redis.opsForValue().get(pointer));
            }
            // 注入用户分区错误，物品写入后必须仍不可见。
            var broken = new FeatureRelease("demo", java.util.UUID.randomUUID());
            redis.opsForValue().set(broken.prefix() + RedisKeys.userFeature(1), "wrong-type");
            var stats = new DatasetFeaturesJob.Stats();
            stats.add(5);
            var fragment = new DatasetFeaturesJob.Data(1, Map.of(1L, stats), Map.of(1L, stats), Map.of(1L, 5d));
            assertThrows(org.springframework.dao.DataAccessException.class, () ->
                    new FeaturePublisher(redis).publish(broken, first.id(), id, 201, fragment));
            assertTrue(redis.hasKey(broken.prefix() + RedisKeys.itemFeature(1)));
            assertFalse(redis.hasKey(broken.manifest()));
            assertEquals(first.id(), redis.opsForValue().get(pointer));
            assertThrows(IllegalStateException.class, () -> reader.bindRelease(broken.id(), "v2"));
            redis.opsForValue().set(broken.manifest(), "v2|truncated");
            assertThrows(IllegalStateException.class, () -> hot.bindRelease(broken.id(), "v2"));
            assertThrows(IllegalStateException.class, () -> reader.bindRelease(broken.id(), "v2"));
            build(first.id(), 201);
            var second = FeatureRelease.parse(redis.opsForValue().get(pointer));
            assertNotEquals(first, second);
            var verify = new DefaultApplicationArguments("--scope=demo", "--dataset-id=" + id,
                    "--verify-release=" + first.id(), "--cutoff-seconds=200");
            job.run(verify);
            redis.opsForHash().put(first.prefix() + RedisKeys.itemFeature(1), "item_pop_norm", "0.0");
            assertThrows(PublicErrorException.class, () -> job.run(verify));
            assertEquals("0.0", redis.opsForHash().get(first.prefix() + RedisKeys.itemFeature(1), "item_pop_norm"));
            assertEquals(second.id(), redis.opsForValue().get(pointer));
            assertTrue(reader.itemFeatures(3).isEmpty());
            assertEquals("5.0", redis.opsForHash().get(second.prefix() + RedisKeys.itemFeature(3), "item_avg_rating"));
        } finally {
            reader.close();
            hot.close();
        }
    }
}
