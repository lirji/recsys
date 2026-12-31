package com.recsys.offline;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.content.Item;
import com.recsys.feature.RedisFeatureService;
import com.recsys.rank.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅由本地验收脚本显式调用，真实文件只读，训练库与缓存随容器销毁。 */
@Testcontainers
class LocalServingIT {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Test void publishedFeaturesMatchIndependentScores() throws Exception {
        var env = System.getenv();
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/dataset/V001__dataset.sql")).execute(source);
        var check = new DatasetPreflightJob(env.get("PROBE_DATA"));
        long cutoff = Long.parseLong(env.get("PROBE_CUTOFF"));
        var snapshot = check.snapshot(cutoff);
        String id = snapshot.summary().digest();
        assertEquals(env.get("PROBE_DATA_ID"), id);
        var args = new DefaultApplicationArguments("--dataset-id=" + id, "--cutoff-seconds=" + cutoff,
                "--scope=local", "--expected-release=none", "--indexes=cf-idf");
        new DatasetImportJob(check, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()).run(args);
        int port = REDIS.getMappedPort(6379);
        var features = new DatasetFeaturesJob(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                REDIS.getHost(), port, "");
        features.run(args);
        var factory = new LettuceConnectionFactory(REDIS.getHost(), port);
        factory.afterPropertiesSet();
        factory.start();
        var redis = new StringRedisTemplate(factory);
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var reader = new RedisFeatureService(redis, new com.recsys.feature.FeatureReadProperties(), metrics);
        try {
            var release = FeatureRelease.parse(redis.opsForValue().get("rec:local:active"));
            // 用相同截点独立重算全部协同、热榜与词表，再让引擎固定到该代评分。
            String manifest = redis.opsForValue().get(release.manifest());
            assertTrue(FeatureRelease.validManifest(manifest));
            assertTrue(manifest.startsWith("v3|" + id + "|" + cutoff + "|"));
            features.run(new DefaultApplicationArguments("--dataset-id=" + id, "--cutoff-seconds=" + cutoff,
                    "--scope=local", "--verify-release=" + release.id(), "--indexes=cf-idf"));
            assertEquals(release.id(), redis.opsForValue().get(release.pointer()));
            assertEquals(manifest, redis.opsForValue().get(release.manifest()));
            System.out.println("已逐键复核特征清单 " + manifest);
            var ids = List.of(1L, 2L, 3L, 4L, 5L);
            var items = new HashMap<Long, Item>();
            for (var movie : snapshot.movies()) {
                if (ids.contains(movie.itemId())) items.put(movie.itemId(), new Item(movie.itemId(),
                        movie.title(), movie.genres().split("[|]")[0], List.of(), "", 0));
            }
            var content = mock(ContentService.class);
            when(content.findByIds(ids)).thenReturn(items);
            var reference = env.get("PROBE_REFERENCE").split(",");
            new ApplicationContextRunner().withBean(ContentService.class, () -> content)
                    .withBean(FeatureService.class, () -> reader)
                    .withUserConfiguration(RuleRankService.class, OnnxRankService.class, RankRouter.class)
                    // Spring 创建 Bean 时会再次绑定特征版本，必须通过容器配置指定本轮发布代。
                    .withPropertyValues("recsys.feature.release=" + release.id(),
                            "recsys.feedback.policy=v2",
                            "recsys.rank.onnx-bundle-dir=" + env.get("PROBE_BUNDLE"),
                            "recsys.rank.onnx-bundle-sha256=" + env.get("PROBE_MANIFEST"))
                    .run(context -> {
                        var router = context.getBean(RankRouter.class);
                        var decision = router.rankWithEvidence(1, ids, "home", "onnx");
                        assertEquals("onnx", decision.served());
                        assertEquals(env.get("PROBE_MODEL"), decision.artifact());
                        assertEquals(ids.size(), decision.items().size());
                        var result = RankComparison.compare(1, ids, reader, content,
                                context.getBean(RuleRankService.class), context.getBean(OnnxRankService.class));
                        assertTrue(result.comparable(), () -> result.reason() + " featureRead="
                                + metrics.find("recsys.feature.read").counters().stream()
                                .map(c -> c.getId().getTag("outcome") + "=" + c.count()).toList());
                        assertTrue(metrics.find("recsys.feature.read").counters().stream()
                                .allMatch(c -> c.count() == 0), "特征降级不能当成有效评分验收");
                        assertEquals(decision.artifact(), result.artifact());
                        assertEquals(ids.size(), result.rows().size());
                        for (var row : result.rows()) {
                            var actual = decision.items().get(row.modelPosition() - 1);
                            assertEquals(row.itemId(), actual.itemId());
                            assertEquals(actual.score(), row.modelScore());
                            assertEquals(Double.parseDouble(reference[ids.indexOf(row.itemId())]), actual.score(), 1e-6);
                        }
                    });
        } finally {
            reader.close();
            factory.destroy();
        }
    }
}
