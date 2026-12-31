package com.recsys.recengine;

import com.pgvector.PGvector;
import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.recengine.persistence.config.EnginePersistenceConfiguration;
import com.recsys.recengine.persistence.mapper.derived.EngineEmbeddingMapper;
import com.recsys.recall.PublishedRecall;
import com.recsys.recall.PublishedVectorIndex;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.*;
import com.recsys.recall.persistence.config.RecallDerivedPersistenceConfiguration;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import com.recsys.recall.persistence.mapper.primary.RecallInputMapper;
import com.recsys.recall.persistence.model.VectorMatch;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 只读验收锁定的 MovieLens small 快照。真实 Spring 选路、JNI 模型与派生库，行为输入为固定探针。 */
class LocalIndexesIT {
    @TempDir Path broken;

    private ApplicationContextRunner app(Path directory, boolean serving) {
        var inputs = mock(RecallInputMapper.class);
        when(inputs.latestPositiveEvents(eq(1L), anyInt())).thenReturn(List.of(1L));
        return app(directory, serving, inputs, System.getenv("DATASET_JDBC_URL"),
                System.getenv("DATASET_DB_USER"), System.getenv("DATASET_DB_PASSWORD"), System.getenv("PROBE_RECALL_SHA256"));
    }

    /** 复用真实读装配，分层验证显式传入独占库与冻结的历史。 */
    static ApplicationContextRunner app(Path directory, boolean serving, RecallInputMapper inputs,
                                        String jdbc, String user, String password, String pin) {
        var config = new HikariConfig();
        config.setJdbcUrl(jdbc);
        config.setUsername(user);
        config.setPassword(password);
        config.setReadOnly(true);
        // 对照项目派生库连接配置与 PostgreSQL 默认配置，不能靠扩大搜索宽度掩盖索引偏差。
        if (serving) config.setConnectionInitSql("SET hnsw.ef_search=200; SET statement_timeout=2000");
        config.setMaximumPoolSize(3);
        return new ApplicationContextRunner()
                .withBean("dataSource", DataSource.class, () -> new HikariDataSource(config), d -> d.setPrimary(true))
                .withBean("derivedDbDataSource", DataSource.class, () -> new HikariDataSource(config))
                .withBean(RecallProperties.class, RecallProperties::new)
                .withBean(RecallInputMapper.class, () -> inputs)
                .withBean(ItemCatalogReader.class, () -> mock(ItemCatalogReader.class))
                .withUserConfiguration(RecallDerivedPersistenceConfiguration.class, EnginePersistenceConfiguration.class,
                        PublishedRecall.class, TwoTowerRecaller.class, MultiInterestRecaller.class,
                        GraphRecaller.class, TigerRecaller.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.SystemEnvironmentPropertySource("compose", Map.of(
                                "RECSYS_RECALL_BUNDLE_ENABLED", "true", "RECSYS_RECALL_BUNDLE_DIRECTORY", directory.toString(),
                                "RECSYS_RECALL_BUNDLE_SHA256", pin,
                                "RECSYS_VECTORS_CUTOFF_SECONDS", "1537799250"))));
    }

    /** 公开目录模式只读验收，不载入任何在线编码器或 OpenAI 密钥。 */
    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "PROBE_CATALOG_ONLY", matches = "true")
    void publicCatalogProfilesWithoutQueryEncoder() {
        var revision = com.recsys.common.embedding.VectorRevision.publicMovies("local48");
        app(Path.of(System.getenv("PROBE_RECALL_DIR")), true)
                .withUserConfiguration(PublishedVectorIndex.class, PublishedEngineVectors.class,
                        VectorRecaller.class, SemanticRecaller.class)
                .withPropertyValues("recsys.embedding.provider=none", "recsys.vectors.enabled=true",
                        "recsys.vectors.scope=" + revision.scope(), "recsys.vectors.dataset=" + revision.dataset(),
                        "recsys.vectors.version=" + System.getenv("PROBE_VECTOR_SHA256"))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(com.recsys.common.embedding.EmbeddingClient.class);
                    var request = new RecallContext(1, 10, "feed", List.of(), Map.of("query", "private"));
                    assertThat(ctx.getBean(SemanticRecaller.class).recall(request)).isEmpty();
                    var channel = ctx.getBean(VectorRecaller.class);
                    var rows = channel.recall(request);
                    assertThat(rows).isNotEmpty().allMatch(r -> Double.isFinite(r.recallScore()));
                    assertThat(channel.recall(new RecallContext(442, 10, "feed"))).isEmpty();
                    var reads = ctx.getBean(EngineEmbeddingMapper.class);
                    assertThat(reads).isInstanceOf(PublishedEngineVectors.class);
                    assertThat(reads.userEmbeddingCount(1)).isEqualTo(1);
                    assertThat(reads.userEmbeddingCount(442)).isZero();
                    assertThat(reads.affinities(1, List.of(rows.getFirst().itemId())).getFirst().affinity())
                            .isEqualTo(rows.getFirst().recallScore());
                    assertThat(ctx.getBean(PublishedVectorIndex.class).items(List.of(1L, 2L))).hasSize(2);
                });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void onlineLookupUsesOnlyPublishedRowsAndModels(boolean serving) {
        app(Path.of(System.getenv("PROBE_RECALL_DIR")), serving)
                .withBean(EmbeddingProperties.class, EmbeddingProperties::new)
                .withUserConfiguration(LocalBgeEmbeddingClient.class, PublishedVectorIndex.class,
                        PublishedEngineVectors.class, VectorRecaller.class, SemanticRecaller.class)
                .withPropertyValues("recsys.embedding.provider=local", "recsys.vectors.enabled=true",
                        "recsys.vectors.scope=local48", "recsys.vectors.dataset=" + System.getenv("PROBE_DATA_ID"),
                        "recsys.vectors.version=" + System.getenv("PROBE_VECTOR_SHA256"))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    var request = new RecallContext(1, 10, "feed", List.of(),
                            Map.of("query", "Toy Story (1995) Adventure Animation Children Comedy Fantasy"))
                            .withBehaviorSequence(List.of(1L, 155168L));
                    assertThat(ctx.getBean(EmbeddingMapper.class)).isInstanceOf(PublishedRecall.class);
                    assertThat(ctx.getBean(SemanticRecaller.class).recall(request).getFirst().itemId()).isEqualTo(1L);
                    var byUser = ctx.getBean(VectorRecaller.class);
                    var nearest = byUser.recall(request);
                    assertThat(nearest).isNotEmpty().allMatch(r -> Double.isFinite(r.recallScore()));
                    assertThat(byUser.recall(new RecallContext(442, 10, "feed"))).isEmpty();
                    var reads = ctx.getBean(EngineEmbeddingMapper.class);
                    assertThat(reads).isInstanceOf(PublishedEngineVectors.class);
                    assertThat(reads.userEmbeddingCount(1)).isEqualTo(1);
                    assertThat(reads.affinities(1, List.of(nearest.getFirst().itemId())).getFirst().affinity())
                            .isEqualTo(nearest.getFirst().recallScore());
                    var rows = new AtomicInteger();
                    reads.itemVectors(List.of(1L, 2L), r -> { rows.incrementAndGet(); r.stop(); });
                    assertThat(rows.get()).isEqualTo(1);
                    var tower = ctx.getBean(TwoTowerRecaller.class);
                    assertThat(tower.recall(request)).extracting(RecallItem::itemId).startsWith(2899L, 3439L);
                    var known = tower.score(1, List.of(2899L, 3439L, Long.MAX_VALUE));
                    assertThat(known).containsOnlyKeys(2899L, 3439L);
                    assertThat(known.get(2899L)).isCloseTo(0.71021257, org.assertj.core.data.Offset.offset(0.000001));
                    assertThat(known.get(3439L)).isCloseTo(0.70950918, org.assertj.core.data.Offset.offset(0.000001));
                    assertThat(ctx.getBean(GraphRecaller.class).recall(request)).extracting(RecallItem::itemId).contains(1197L);
                    assertTigerPrefixes(ctx.getBean(PublishedRecall.class));
                    assertMindBatchMatchesSeparateQueries(ctx.getBean(PublishedRecall.class));
                    var mind = ctx.getBean(MultiInterestRecaller.class);
                    assertThat(mind.recall(request)).extracting(RecallItem::itemId).contains(1718L, 131724L, 52328L, 56286L);
                    assertThat(mind.recall(request.withBehaviorSequence(List.of(Long.MAX_VALUE)))).isEmpty();
                    assertThat(ctx.getBean(TigerRecaller.class).recall(request)).isNotEmpty();
                });
    }

    /** 用真实码本覆盖精确、两级、一级、空路径以及跨批重复，逐项对照原查询。 */
    static void assertTigerPrefixes(PublishedRecall published) {
        var code = published.codesForItems(new Long[]{1L}).getFirst();
        int a = code.c0(), b = code.c1();
        var paths = new ArrayList<>(List.of(code.codes(), new int[]{a, b, -1},
                new int[]{a, -1, -1}, new int[]{-1, -1, -1}));
        var expected = new ArrayList<>(List.of(published.matchingThreeLevels(a, b, code.c2()),
                published.matchingTwoLevels(a, b), published.matchingFirstLevel(a), List.<Long>of()));
        while (paths.size() < 65) {
            paths.add(code.codes());
            expected.add(expected.getFirst());
        }
        assertThat(published.tigerPrefixes(paths)).containsExactlyElementsOf(expected);
        assertThat(published.tigerPrefixes(List.of())).isEmpty();
    }

    /** 同一兴趣首尾重复，核对各路截断、同分次序和合并前的重复命中。 */
    static void assertMindBatchMatchesSeparateQueries(PublishedRecall published) {
        float[] x = new float[64];
        float[] y = new float[64];
        x[0] = y[1] = 1;
        var vectors = List.of(new PGvector(x), new PGvector(y), new PGvector(x));
        var expected = vectors.stream()
                .flatMap(v -> published.nearestMultiInterestItems(v, published.model(), 7).stream())
                .toList();
        var actual = new ArrayList<VectorMatch>();
        published.forEachMindMatch(vectors, published.model(), 7, actual::add);
        assertThat(actual).hasSize(21).containsExactlyElementsOf(expected);
        actual.clear();
        published.forEachMindMatch(vectors, "unpublished-" + published.model(), 7, actual::add);
        assertThat(actual).isEmpty();
    }

    @Test void damagedTowerOnlyDisablesItsOwnChannel() throws Exception {
        Path source = Path.of(System.getenv("PROBE_RECALL_DIR"));
        for (var name : List.of("manifest.json", "tower_schema.json", "lightgcn_schema.json", "mind_schema.json",
                "mind_user.onnx", "mind_item_vocab.csv", "tiger_schema.json", "tiger.onnx")) {
            Files.copy(source.resolve(name), broken.resolve(name));
        }
        Files.writeString(broken.resolve("user_tower.onnx"), "wrong");
        app(broken, true).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var request = new RecallContext(1, 3, "feed");
            assertThat(ctx.getBean(TwoTowerRecaller.class).isReady()).isFalse();
            assertThat(ctx.getBean(TwoTowerRecaller.class).recall(request)).isEmpty();
            assertThat(ctx.getBean(GraphRecaller.class).recall(request)).isNotEmpty();
            assertThat(ctx.getBean(MultiInterestRecaller.class).isReady()).isTrue();
            assertThat(ctx.getBean(TigerRecaller.class).isReady()).isTrue();
        });
    }
}
