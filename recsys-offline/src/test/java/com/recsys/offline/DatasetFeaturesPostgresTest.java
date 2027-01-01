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
import org.springframework.data.redis.core.script.RedisScript;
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

    @BeforeAll static void schema() {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(source);
    }

    @BeforeEach void prepare() throws Exception {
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

    /** 全量验证只使用测试容器，独立 scope 的首次封存不能生成任何 active 指针。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "dataset.stage.path", matches = ".+")
    void stageMovieLensWithoutActivation() throws Exception {
        var files = new DatasetPreflightJob(System.getProperty("dataset.stage.path"));
        var snapshot = files.inspect(files.inspect(253402300799L).end());
        assertEquals(100836, snapshot.ratings());
        String dataset = "--dataset-id=" + snapshot.digest();
        String cutoff = "--cutoff-seconds=" + snapshot.end();
        new DatasetImportJob(files, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .run(new DefaultApplicationArguments(dataset, cutoff));
        var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                REDIS.getHost(), REDIS.getMappedPort(6379), "");
        var staged = job.execute(new DefaultApplicationArguments("--scope=movielens", dataset, cutoff, "--stage-only=true"));
        assertFalse(redis.hasKey(staged.pointer()));
        assertTrue(FeatureRelease.validManifest(redis.opsForValue().get(staged.manifest())));
        job.run(new DefaultApplicationArguments("--scope=movielens", dataset, cutoff, "--verify-release=" + staged.id()));
        assertFalse(redis.hasKey(staged.pointer()));
        assertTrue(redis.getExpire(staged.manifest()) < redis.getExpire(staged.prefix() + RedisKeys.HOT_RECALL));
    }

    /** 将两代和五列训练样本封存在独占目录。只导出本用例创建的库，禁止携带其它测试的键。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "dataset.freeze.output", matches = ".+")
    void exportReadOnlyRehearsal() throws Exception {
        var directory = Files.createDirectory(Path.of(System.getProperty("dataset.freeze.output")));
        var files = new DatasetPreflightJob(System.getProperty("dataset.stage.path"));
        var source = files.snapshot(files.inspect(253402300799L).end());
        long end = source.summary().end();
        String dataset = "--dataset-id=" + source.summary().digest();
        String cutoff = "--cutoff-seconds=" + end;
        new DatasetImportJob(files, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .run(new DefaultApplicationArguments(dataset, cutoff));
        var timeline = new DatasetTimeline(source, end, 5);
        for (int part = 0; part < timeline.count(); part++) {
            var samples = DatasetSampleCsv.render(timeline.next(part), false, 5, timeline.split());
            Files.write(directory.resolve("samples-" + part + ".csv"), samples.bytes());
        }
        try (var isolated = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
            isolated.start();
            var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                    isolated.getHost(), isolated.getMappedPort(6379), "");
            var args = new DefaultApplicationArguments("--scope=local48", dataset, cutoff, "--stage-only=true");
            var previous = job.execute(args);
            var current = job.execute(args);
            var members = ReleaseAuditPlan.JSON.createArrayNode();
            for (var release : List.of(previous, current)) {
                job.run(new DefaultApplicationArguments("--scope=local48", dataset, cutoff, "--verify-release=" + release.id()));
                members.addObject().put("release", release.id())
                        .put("manifest", read(isolated, "GET", release.manifest()))
                        .put("expires", Long.parseLong(read(isolated, "EXPIRETIME", release.manifest())));
            }
            assertEquals("0", read(isolated, "EXISTS", current.pointer()));
            assertEquals("OK", read(isolated, "SAVE"));
            isolated.copyFileFromContainer("/data/dump.rdb", directory.resolve("dump.rdb").toString());
            Files.writeString(directory.resolve("generations.json"), members.toString());
        }
    }

    private static String read(GenericContainer<?> server, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("redis-cli", "--raw"));
        command.addAll(List.of(args));
        var result = server.execInContainer(command.toArray(String[]::new));
        assertEquals(0, result.getExitCode());
        return result.getStdout().strip();
    }

    @Test void stageKeepsActiveReleaseAndRejectsMixedModes() throws Exception {
        var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                REDIS.getHost(), REDIS.getMappedPort(6379), "");
        var prior = job.execute(new DefaultApplicationArguments("--scope=stage", "--dataset-id=" + id,
                "--cutoff-seconds=200", "--expected-release=none"));
        String before = redis.opsForValue().get(prior.manifest());
        var args = new DefaultApplicationArguments("--scope=stage", "--dataset-id=" + id,
                "--cutoff-seconds=201", "--stage-only=true");
        var staged = job.execute(args);
        assertNotEquals(prior, staged);
        assertEquals(prior.id(), redis.opsForValue().get(prior.pointer()));
        assertEquals(before, redis.opsForValue().get(prior.manifest()));
        var verify = new DefaultApplicationArguments("--scope=stage", "--dataset-id=" + id,
                "--cutoff-seconds=201", "--verify-release=" + staged.id());
        job.run(verify);
        assertNotEquals(staged, job.execute(args));
        redis.delete(staged.prefix() + RedisKeys.itemFeature(1));
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        for (String conflict : List.of("--verify-release=" + prior.id(), "--expected-release=" + prior.id(),
                "--stage-only=false")) {
            assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments(
                    "--scope=stage", "--dataset-id=" + id, "--cutoff-seconds=201", "--stage-only=true", conflict)));
        }
        assertEquals(prior.id(), redis.opsForValue().get(prior.pointer()));
    }

    @Test void rejectsManifestUnableToCoverQualityWindowAndSubstitutedHotMember() throws Exception {
        var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                REDIS.getHost(), REDIS.getMappedPort(6379), "");
        var staged = job.execute(new DefaultApplicationArguments("--scope=window", "--dataset-id=" + id,
                "--cutoff-seconds=200", "--stage-only=true"));
        var verify = new DefaultApplicationArguments("--scope=window", "--dataset-id=" + id,
                "--cutoff-seconds=200", "--verify-release=" + staged.id());
        var hot = staged.prefix() + RedisKeys.HOT_RECALL;
        redis.opsForZSet().add(hot, "2", 9);
        redis.opsForZSet().remove(hot, "1");
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        redis.opsForZSet().add(hot, "1", 9);
        redis.opsForZSet().remove(hot, "2");
        job.run(verify);
        assertTrue(redis.expire(staged.manifest(), java.time.Duration.ofSeconds(ReleaseQuality.TTL - 1)));
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        assertFalse(redis.hasKey(staged.pointer()));
    }

    @Test void refusesShortLivedDataImmediatelyBeforePointerSwap() {
        var release = new FeatureRelease("expiry", java.util.UUID.randomUUID());
        var previous = new FeatureRelease("expiry", java.util.UUID.randomUUID());
        redis.opsForValue().set(previous.pointer(), previous.id());
        String key = release.prefix() + RedisKeys.itemFeature(1);
        // 模拟分区读回成功后、最终原子发布前，早期页被缩短有效期。
        var interrupted = new StringRedisTemplate(factory) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                if (keys.contains(release.manifest())) {
                    assertTrue(redis.expire(key, java.time.Duration.ofMinutes(5)));
                }
                return super.execute(script, keys, args);
            }
        };
        var stats = new DatasetFeaturesJob.Stats();
        stats.add(5);
        var fragment = new DatasetFeaturesJob.Data(1, Map.of(1L, stats), Map.of(1L, stats), Map.of(1L, 5d));
        assertThrows(PublicErrorException.class, () ->
                new FeaturePublisher(interrupted).publish(release, previous.id(), id, 201, fragment));
        assertTrue(redis.getExpire(key) > 0 && redis.getExpire(key) <= 300);
        assertFalse(redis.hasKey(release.manifest()));
        assertEquals(previous.id(), redis.opsForValue().get(previous.pointer()));
    }

    @AfterEach void stop() { factory.destroy(); }

    private void build(String expected, int cutoff) throws Exception {
        OfflineApplication.main(new String[]{"--job=dataset-features", "--scope=demo", "--expected-release=" + expected,
                "--dataset-id=" + id, "--cutoff-seconds=" + cutoff, "--DATASET_JDBC_URL=" + PG.getJdbcUrl(),
                "--DATASET_DB_USER=" + PG.getUsername(), "--DATASET_DB_PASSWORD=" + PG.getPassword(),
                "--DATASET_REDIS_HOST=" + REDIS.getHost(), "--DATASET_REDIS_PORT=" + REDIS.getMappedPort(6379)});
    }

    @Test void publishesEveryIndexOrNoneAndChecksScoresWithoutRepair() throws Exception {
        Files.writeString(directory.resolve("movies.csv"),
                "movieId,title,genres\n1,Running,Drama\n2,Funny,Comedy\n3,Walking,Family\n4,Later,Family\n");
        Files.writeString(directory.resolve("ratings.csv"), "userId,movieId,rating,timestamp\n"
                + "1,1,5,100\n1,2,4,100\n2,1,5,100\n2,2,4,100\n2,3,5,101\n2,4,5,201\n3,4,1,100\n");
        var check = new DatasetPreflightJob(directory.toString());
        String data = check.inspect(100001).digest();
        new DatasetImportJob(check, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()).run(
                new DefaultApplicationArguments("--dataset-id=" + data, "--cutoff-seconds=100001"));
        var job = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                REDIS.getHost(), REDIS.getMappedPort(6379), "");
        var args = new DefaultApplicationArguments("--scope=indexed", "--dataset-id=" + data,
                "--expected-release=none", "--cutoff-seconds=200", "--indexes=cf-idf");
        job.run(args);
        var active = FeatureRelease.parse(redis.opsForValue().get("rec:indexed:active"));
        String manifest = redis.opsForValue().get(active.manifest());
        assertTrue(FeatureRelease.validManifest(manifest));
        assertTrue(manifest.startsWith("v3|" + data + "|200|6|4|3|3|3|1|2|4|"));
        assertFalse(FeatureRelease.validManifest(manifest.replace("|3|1|2|4|", "|3|0|2|4|")));
        String prefix = active.prefix();
        assertEquals("4", redis.opsForValue().get(prefix + RedisKeys.IDF_DOC_COUNT));
        assertEquals("1.916291", redis.opsForHash().get(prefix + RedisKeys.IDF_LEXEMES, "run"));
        assertEquals("1.916291", redis.opsForHash().get(prefix + RedisKeys.IDF_TERMS, "running"));
        var context = new RecallContext(1, 10, "feed").withRecentPositiveItems(List.of(1L));
        var props = new RecallProperties();
        var i2i = new com.recsys.recall.channel.I2iRecaller(null, redis, props);
        var swing = new com.recsys.recall.channel.SwingRecaller(null, redis, props);
        var u2u = new com.recsys.recall.channel.UserCfRecaller(redis, props);
        for (String key : List.of(RedisKeys.i2i(1), RedisKeys.swing(1), RedisKeys.u2u(1))) {
            redis.opsForZSet().add(key, "999", 500);
            assertTrue(redis.getExpire(prefix + key) > 0);
        }
        i2i.bindRelease(active.id(), "v2");
        swing.bindRelease(active.id(), "v2");
        u2u.bindRelease(active.id(), "v2");
        assertEquals(List.of(2L, 3L), i2i.recall(context).stream().map(r -> r.itemId()).toList());
        assertEquals(1.0 / 3, swing.recall(context).getFirst().recallScore(), 1e-12);
        assertEquals(List.of(3L), u2u.recall(context).stream().map(r -> r.itemId()).toList());
        var verify = new DefaultApplicationArguments("--scope=indexed", "--dataset-id=" + data,
                "--verify-release=" + active.id(), "--cutoff-seconds=200", "--indexes=cf-idf");
        job.run(verify);
        assertThrows(PublicErrorException.class, () -> job.run(args));
        var sparse = new DefaultApplicationArguments("--scope=indexed", "--dataset-id=" + data,
                "--expected-release=" + active.id(), "--cutoff-seconds=100", "--indexes=cf-idf");
        assertThrows(PublicErrorException.class, () -> job.run(sparse));
        assertEquals(active.id(), redis.opsForValue().get(active.pointer()));
        var obs = directory.resolve("observations.json");
        String pin = FrozenFeedbackTest.write(obs, FrozenFeedbackTest.sample("indexed", data, "SANDBOX",
                FrozenFeedbackTest.T, 120, 4));
        // 此夹具训练截点是秒，曝光水位是毫秒。先证明超出范围不能切换，再精确设置兼容截点。
        assertThrows(PublicErrorException.class, () -> job.run(new DefaultApplicationArguments("--scope=indexed",
                "--dataset-id=" + data, "--cutoff-seconds=200", "--indexes=cf-idf",
                "--observations=" + obs, "--observations-sha256=" + pin, "--expected-release=" + active.id())));
        assertEquals(active.id(), redis.opsForValue().get(active.pointer()));
        job.run(new DefaultApplicationArguments("--scope=indexed", "--dataset-id=" + data,
                "--cutoff-seconds=100001", "--indexes=cf-idf", "--observations=" + obs,
                "--observations-sha256=" + pin, "--expected-release=" + active.id()));
        var next = FeatureRelease.parse(redis.opsForValue().get(active.pointer()));
        String nextManifest = redis.opsForValue().get(next.manifest());
        String modelKey = next.prefix() + RedisKeys.BANDIT_MODEL;
        String content = redis.opsForValue().get(modelKey);
        assertEquals(ExperimentReportBinding.digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                FeatureRelease.banditDigest(nextManifest));
        var audit = new DefaultApplicationArguments("--scope=indexed", "--dataset-id=" + data,
                "--cutoff-seconds=100001", "--indexes=cf-idf", "--observations=" + obs,
                "--observations-sha256=" + pin, "--verify-release=" + next.id());
        job.run(audit);
        // 旧代仍可核验，但任何索引比清单先失效都会让实例在有效期内丢失候选。
        job.run(verify);
        String indexKey = prefix + RedisKeys.u2u(1);
        assertTrue(redis.expire(indexKey, java.time.Duration.ofMinutes(5)));
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        assertTrue(redis.getExpire(indexKey) <= 300);
        assertTrue(redis.expire(indexKey, java.time.Duration.ofDays(7)));
        job.run(verify);
        assertTrue(redis.persist(active.manifest()));
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        assertEquals(-1L, redis.getExpire(active.manifest()));
        assertTrue(redis.expire(active.manifest(), java.time.Duration.ofHours(1)));
        job.run(verify);
        assertEquals(next.id(), redis.opsForValue().get(active.pointer()));
        redis.opsForValue().set(modelKey, "{}", java.time.Duration.ofMinutes(5));
        assertThrows(PublicErrorException.class, () -> job.run(audit));
        assertEquals("{}", redis.opsForValue().get(modelKey));
        redis.opsForZSet().add(prefix + RedisKeys.u2u(1), "3", 99);
        assertThrows(PublicErrorException.class, () -> job.run(verify));
        assertEquals(99d, redis.opsForZSet().score(prefix + RedisKeys.u2u(1), "3"));
        redis.delete(prefix + RedisKeys.u2u(1));
        assertTrue(u2u.recall(context).isEmpty());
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
