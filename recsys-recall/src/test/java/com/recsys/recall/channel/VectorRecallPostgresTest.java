package com.recsys.recall.channel;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.common.recall.RecallChannel;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import com.recsys.recall.persistence.config.RecallDerivedPersistenceConfiguration;
import com.recsys.recall.persistence.config.RecallPersistenceConfiguration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 派生库与主库放入互斥标记，验证 pgvector 评分、NULL映射和数据源选择。 */
@Testcontainers
class VectorRecallPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    private JdbcTemplate primary;
    private JdbcTemplate derived;
    private AnnotationConfigApplicationContext context;
    private VectorRecaller vector;
    private SemanticRecaller semantic;
    private EmbeddingClient embedding;
    private ItemCatalogReader catalog;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare() {
        primary = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        primary.execute("CREATE EXTENSION IF NOT EXISTS vector; CREATE SCHEMA IF NOT EXISTS derived");
        derived = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl() + "&currentSchema=derived,public",
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        for (String schema : List.of("public", "derived")) {
            primary.execute("CREATE TABLE IF NOT EXISTS " + schema + ".user_embedding (user_id BIGINT PRIMARY KEY, embedding vector(3));"
                    + "COMMENT ON TABLE " + schema + ".user_embedding IS '向量召回契约测试用户表';"
                    + "COMMENT ON COLUMN " + schema + ".user_embedding.user_id IS '用户标识';"
                    + "COMMENT ON COLUMN " + schema + ".user_embedding.embedding IS '允许缺失的用户向量';"
                    + "CREATE TABLE IF NOT EXISTS " + schema + ".item_embedding (item_id BIGINT PRIMARY KEY, embedding vector(3));"
                    + "COMMENT ON TABLE " + schema + ".item_embedding IS '向量召回契约测试物品表';"
                    + "COMMENT ON COLUMN " + schema + ".item_embedding.item_id IS '物品标识';"
                    + "COMMENT ON COLUMN " + schema + ".item_embedding.embedding IS '允许缺失的物品向量';"
                    + "TRUNCATE " + schema + ".item_embedding, " + schema + ".user_embedding");
        }
        primary.update("INSERT INTO public.item_embedding VALUES (999,'[1,0,0]')");
        derived.update("INSERT INTO user_embedding VALUES (7,'[1,0,0]'),(8,NULL)");
        derived.update("INSERT INTO item_embedding VALUES (101,'[1,0,0]'),(102,'[0,1,0]'),(103,NULL)");
        RecallProperties props = new RecallProperties();
        props.getQuota().setVector(3);
        props.getQuota().setSemantic(1);
        context = new AnnotationConfigApplicationContext();
        context.registerBean("dataSource", DataSource.class, primary::getDataSource, definition -> definition.setPrimary(true));
        context.registerBean("derivedDbDataSource", DataSource.class, derived::getDataSource);
        context.register(RecallPersistenceConfiguration.class, RecallDerivedPersistenceConfiguration.class);
        context.refresh();
        EmbeddingMapper mapper = context.getBean(EmbeddingMapper.class);
        vector = new VectorRecaller(mapper, props);
        catalog = mock(ItemCatalogReader.class);
        embedding = mock(EmbeddingClient.class);
        ObjectProvider<EmbeddingClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(embedding);
        when(embedding.embedText(anyString())).thenReturn(new float[]{1, 0, 0});
        semantic = new SemanticRecaller(mapper, catalog, provider, props);
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
    }

    @Test
    void sessionFactoriesKeepSourceIdentityAndMapperOwnership() {
        SqlSessionFactory primary = context.getBean("sqlSessionFactory", SqlSessionFactory.class);
        SqlSessionFactory derivedFactory = context.getBean("derivedSqlSessionFactory", SqlSessionFactory.class);
        assertThat(primary.getConfiguration().getEnvironment().getDataSource()).isSameAs(context.getBean("dataSource"));
        assertThat(derivedFactory.getConfiguration().getEnvironment().getDataSource()).isSameAs(derived.getDataSource());
        assertThat(primary.getConfiguration().hasMapper(EmbeddingMapper.class)).isFalse();
        assertThat(derivedFactory.getConfiguration().hasMapper(EmbeddingMapper.class)).isTrue();
    }

    @Test
    void vectorScoresAndMissingValuesMatchOriginalSemantics() {
        List<RecallItem> rows = vector.recall(new RecallContext(7, 10, "home"));
        assertThat(rows).extracting(RecallItem::itemId).containsExactly(101L, 102L, 103L);
        assertThat(rows).extracting(RecallItem::recallScore).containsExactly(1.0, 0.0, 0.0);
        assertThat(rows).allMatch(row -> row.channel() == RecallChannel.VECTOR);
        assertThat(vector.recall(new RecallContext(8, 10, "home"))).isEmpty();
        assertThat(vector.recall(new RecallContext(99, 10, "home"))).isEmpty();
    }

    @Test
    void semanticQueryUsesTheSameAnnWithItsOwnChannelAndLimit() {
        var preview = new RecallContext(7, 10, "search", List.of(),
                Map.of("query", "space", SemanticRecaller.LOCAL_ONLY, "true"));
        assertThat(semantic.supportsPreview()).isFalse();
        assertThat(semantic.recall(preview)).isEmpty();
        List<RecallItem> rows = semantic.recall(new RecallContext(7, 10, "search", List.of(), Map.of("query", "space")));
        assertThat(rows).containsExactly(new RecallItem(101, 1, RecallChannel.SEMANTIC));
        verify(embedding).embedText("space");
        when(embedding.localOnly()).thenReturn(true);
        assertThat(semantic.supportsPreview()).isTrue();
        assertThat(semantic.recall(preview)).isEqualTo(rows);
        verifyNoInteractions(catalog);
    }

    @Test
    void implicitQueryAndFailedEmbeddingRetainTheirFallbacks() {
        when(catalog.recentTitles(7, 10)).thenReturn(List.of("Space", "Alien"));
        assertThat(semantic.recall(new RecallContext(7, 10, "home"))).hasSize(1);
        verify(embedding).embedText("Space Alien");
        when(embedding.embedText(anyString())).thenThrow(new IllegalStateException("test unavailable"));
        assertThat(semantic.recall(new RecallContext(7, 10, "home"))).isEmpty();
    }

    @Test void requestVectorChangesNeighborsWithoutMutatingFrozenRows() {
        var revision = com.recsys.common.embedding.VectorRevision.publicMovies("local48");
        var db = context.getBean(com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper.class);
        var inputs = context.getBean(com.recsys.recall.persistence.mapper.primary.RecallInputMapper.class);
        primary.execute("""
                CREATE TABLE user_behavior (id bigserial primary key,user_id bigint,item_id bigint,
                    action text,value double precision,exposure_id text,ts timestamp);
                CREATE SCHEMA training_v1;
                CREATE TABLE training_v1.vector_release (version text, dataset_id text, scope text, cutoff_seconds bigint, published_at timestamptz);
                CREATE TABLE training_v1.item_vector_v2 (version text, item_id bigint, embedding vector(768));
                CREATE TABLE training_v1.user_vector_v2 (version text, user_id bigint, embedding vector(768));
                """);
        try {
            var x = new float[768];
            var y = new float[768];
            x[0] = 1;
            y[1] = 1;
            derived.update("INSERT INTO training_v1.vector_release VALUES (?,?,?,?,now())", revision.version(),
                    revision.dataset(), revision.scope(), revision.cutoffSeconds());
            derived.update("INSERT INTO training_v1.item_vector_v2 VALUES (?,1,?::vector),(?,2,?::vector),('other',3,?::vector)",
                    revision.version(), java.util.Arrays.toString(x), revision.version(), java.util.Arrays.toString(y),
                    java.util.Arrays.toString(x));
            derived.update("INSERT INTO training_v1.user_vector_v2 VALUES (?,7,?::vector)", revision.version(), java.util.Arrays.toString(x));
            var index = new com.recsys.recall.PublishedVectorIndex(db, null, revision.scope(), revision.dataset(),
                    revision.cutoffSeconds(), revision.version());
            vector.bindPublished(index);
            var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            var source = new com.recsys.recall.RecentVectorSource(inputs, db, index, metrics, false);
            assertThat(index.byUser(7, 2).getFirst().itemId()).isEqualTo(1);
            primary.execute("""
                    INSERT INTO user_behavior(user_id,item_id,action,value,exposure_id,ts) VALUES
                    (7,2,'IMPRESSION',NULL,NULL,(now() AT TIME ZONE 'UTC')),(7,2,'PLAY',NULL,NULL,(now() AT TIME ZONE 'UTC')),
                    (7,2,'LIKE',NULL,NULL,(now() AT TIME ZONE 'UTC')-interval '8 days'),(7,2,'LIKE',NULL,NULL,(now() AT TIME ZONE 'UTC')+interval '1 day'),
                    (7,2,'CLICK',NULL,'me-v1/isolated',(now() AT TIME ZONE 'UTC')),(7,3,'CLICK',NULL,NULL,(now() AT TIME ZONE 'UTC')),
                    (8,2,'CLICK',NULL,NULL,(now() AT TIME ZONE 'UTC'));
                    """);
            assertThat(source.resolve(7)).isNull();
            assertThat(inputs.vectorSignals(8, "me-v1/")).hasSize(1);
            assertThat(db.blend(revision, 8, List.of(new com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper.Weight(2, 1))))
                    .isNotNull();
            var cold = source.resolve(8);
            assertThat(cold).isNotNull();
            assertThat(index.byProfile(8, cold, 2).getFirst().itemId()).isEqualTo(2);
            assertThat(index.hasProfile(8)).isZero();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> index.byProfile(7, cold, 1));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> cold.valuesFor(8, "a".repeat(64)));
            primary.execute("""
                    INSERT INTO user_behavior(user_id,item_id,action,ts) VALUES
                    (7,2,'CLICK',(now() AT TIME ZONE 'UTC')),(7,2,'LIKE',(now() AT TIME ZONE 'UTC'));
                    """);
            var profile = source.resolve(7);
            var snapshot = new RecallContext(7, 3, "feed", List.of(), Map.of(), List.of(), null, null, null, profile)
                    .withRecentPositiveItems(List.of()).withBehaviorSequence(List.of(1L));
            assertThat(vector.recall(snapshot).getFirst().itemId()).isEqualTo(2);
            var scores = source.affinity(7, profile, List.of(1L,2L,3L));
            assertThat(scores).containsOnlyKeys(1L,2L);
            assertThat(scores.get(2L)).isGreaterThan(scores.get(1L));
            assertThat(index.byUser(7, 2).getFirst().itemId()).isEqualTo(1);
            primary.execute("INSERT INTO user_behavior(user_id,item_id,action,value,ts) VALUES (7,2,'RATING',1,(now() AT TIME ZONE 'UTC'))");
            assertThat(source.resolve(7)).isNull();
            assertThat(vector.recall(snapshot).getFirst().itemId()).isEqualTo(2);
            primary.execute("INSERT INTO user_behavior(user_id,item_id,action,value,ts) VALUES "
                    + "(7,2,'RATING',4,(now() AT TIME ZONE 'UTC')-interval '2 days')");
            // 晚写入的旧评分不能恢复被低分覆盖的物品。
            assertThat(source.resolve(7)).isNull();
            primary.execute("DELETE FROM user_behavior WHERE user_id IN (7,8)");
            primary.execute("INSERT INTO user_behavior(user_id,item_id,action,value,ts) VALUES "
                    + "(7,2,'RATING',4,(now() AT TIME ZONE 'UTC')-interval '3 days')");
            var aged = source.resolve(7).valuesFor(7, revision.version());
            assertThat(aged[1] / aged[0]).isCloseTo(0.5f, org.assertj.core.data.Offset.offset(0.001f));
            assertThat(source.resolve(8)).isNull();
            assertThat(metrics.find("recsys.vector.recent").tag("outcome","unavailable").counter()).isNull();
            primary.execute("DROP TABLE user_behavior");
            assertThat(source.resolve(7)).isNull();
            assertThat(metrics.get("recsys.vector.recent").tag("outcome","unavailable").counter().count()).isEqualTo(1);
        } finally {
            primary.execute("DROP TABLE IF EXISTS user_behavior; DROP SCHEMA training_v1 CASCADE");
        }
    }

    @Test void pinnedVersionNeverLeaksLegacyCandidatesOrCrossSpaceScores() {
        var db = context.getBean(com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper.class);
        when(embedding.dimension()).thenReturn(768);
        when(embedding.indexSpace()).thenReturn("fixture-v1");
        String dataset = "1".repeat(64);
        String revision = com.recsys.common.embedding.VectorRevision.of("local", dataset, 10, embedding).version();
        derived.execute("""
                CREATE SCHEMA training_v1;
                CREATE TABLE training_v1.vector_release (version text, dataset_id text, scope text, cutoff_seconds bigint, published_at timestamptz);
                CREATE TABLE training_v1.item_vector_v2 (version text, item_id bigint, embedding vector(768));
                CREATE TABLE training_v1.user_vector_v2 (version text, user_id bigint, embedding vector(768));
                """);
        try {
            var q = new float[768];
            q[0] = 1;
            when(embedding.embedText("local")).thenReturn(q);
            derived.update("INSERT INTO training_v1.vector_release VALUES (?,?,'local',10,NULL)", revision, dataset);
            derived.update("INSERT INTO training_v1.item_vector_v2 VALUES (?,888,?::vector),('other',999,?::vector)",
                    revision, java.util.Arrays.toString(q), java.util.Arrays.toString(q));
            derived.update("INSERT INTO training_v1.user_vector_v2 VALUES (?,7,?::vector)", revision, java.util.Arrays.toString(q));
            java.util.function.Supplier<com.recsys.recall.PublishedVectorIndex> open = () ->
                    new com.recsys.recall.PublishedVectorIndex(db, embedding, "local", dataset, 10, revision);
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, open::get);
            derived.update("UPDATE training_v1.vector_release SET published_at=now()");
            when(embedding.indexSpace()).thenReturn("fixture-v2");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, open::get);
            when(embedding.indexSpace()).thenReturn("fixture-v1");
            var index = open.get();
            vector.bindPublished(index);
            semantic.bindPublished(index);
            var ctx = new RecallContext(7, 10, "feed", List.of(), Map.of("query", "local"));
            assertThat(vector.recall(ctx)).extracting(RecallItem::itemId).containsExactly(888L);
            assertThat(vector.recall(new RecallContext(8, 10, "feed"))).isEmpty();
            assertThat(semantic.recall(ctx)).extracting(RecallItem::itemId).containsExactly(888L);
            assertThat(index.items(List.of(888L))).hasSize(1);
            assertThat(index.hasProfile(7)).isEqualTo(1);
            assertThat(index.affinity(7, List.of(888L)).getFirst().score()).isEqualTo(1);
            assertThat(index.affinity(8, List.of(888L))).isEmpty();
            when(embedding.embedText("local")).thenReturn(new float[768]);
            assertThat(semantic.recall(ctx)).isEmpty();
            derived.update("UPDATE training_v1.vector_release SET published_at=NULL");
            assertThat(vector.recall(ctx)).isEmpty();
            assertThat(index.items(List.of(888L))).isEmpty();
        } finally {
            derived.execute("DROP SCHEMA training_v1 CASCADE");
        }
    }
}
