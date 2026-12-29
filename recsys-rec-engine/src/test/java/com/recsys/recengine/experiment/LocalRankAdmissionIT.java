package com.recsys.recengine.experiment;

import com.recsys.common.content.ItemCatalogReader;
import com.recsys.common.recall.*;
import com.recsys.recall.MultiChannelRecallService;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.HotRecaller;
import com.recsys.recall.channel.UserCfRecaller;
import com.recsys.recall.execution.RecallExecution;
import com.recsys.content.ContentService;
import com.recsys.content.Item;
import com.recsys.feature.RedisFeatureService;
import com.recsys.persistence.spring.PrimaryMybatisConfiguration;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.OnnxRankService;
import com.recsys.rank.RankRouter;
import com.recsys.rank.RuleRankService;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 两套独立 Spring 容器、模型会话、特征连接和启动号。目录只提供已冻结的五项分类。 */
@Testcontainers
class LocalRankAdmissionIT {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    private ApplicationContextRunner member(String instance, boolean bootstrap) {
        var e = System.getenv();
        var root = e.get("PROBE_BUNDLE");
        var access = mock(ResourceAccess.class);
        when(access.scope()).thenReturn("local48");
        when(access.actor()).thenReturn("isolated");
        var items = new LinkedHashMap<Long, Item>();
        for (long i = 1; i <= 5; i++) {
            items.put(i, new Item(i, "probe", i <= 2 ? "Adventure" : "Comedy", List.of(), "", 0));
        }
        var content = mock(ContentService.class);
        when(content.findByIds(List.copyOf(items.keySet()))).thenReturn(items);
        var p = new ExperimentProperties();
        var rank = new ExperimentProperties.Layer();
        var base = new ExperimentProperties.Variant();
        base.setName("v1"); base.setParams(Map.of("strategy", "v1"));
        var other = new ExperimentProperties.Variant();
        other.setName("onnx"); other.setParams(Map.of("strategy", "onnx"));
        rank.setVariants(List.of(base, other));
        p.setLayers(Map.of("rank", rank));
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        var factory = new LettuceConnectionFactory(e.get("DATASET_REDIS_HOST"), Integer.parseInt(e.get("DATASET_REDIS_PORT")));
        return new ApplicationContextRunner()
                .withBean("dataSource", javax.sql.DataSource.class, () -> ds)
                .withBean(ExperimentVersionMapper.class, () -> {
                    try {
                        return new SqlSessionTemplate(new PrimaryMybatisConfiguration().sqlSessionFactory(ds))
                                .getMapper(ExperimentVersionMapper.class);
                    } catch (Exception ex) { throw new IllegalStateException(ex); }
                })
                .withBean(ResourceAccess.class, () -> access)
                .withBean(ExperimentProperties.class, () -> p)
                .withBean(ContentService.class, () -> content)
                .withBean(LettuceConnectionFactory.class, () -> factory)
                .withBean(StringRedisTemplate.class, () -> new StringRedisTemplate(factory))
                .withUserConfiguration(RedisFeatureService.class, RuleRankService.class, RankRouter.class,
                        OnnxRankService.class, RankAdmission.class, ServingWindow.class, ExperimentAuthority.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.SystemEnvironmentPropertySource("compose", Map.of(
                                "RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION", "true",
                                "RECSYS_RANK_PROBE_FILE", root + "/probe.json",
                                "RECSYS_RANK_PROBE_SHA256", e.get("PROBE_REFERENCE_SHA256")))))
                .withPropertyValues("recsys.experiment.versions.enabled=true",
                        "recsys.experiment.versions.commands=true", "recsys.experiment.versions.instance=" + instance,
                        "recsys.experiment.versions.bootstrap=" + bootstrap,
                        "recsys.rank.onnx-bundle-dir=" + root, "recsys.rank.onnx-bundle-sha256=" + e.get("PROBE_MANIFEST"),
                        "recsys.feedback.policy=v2",
                        "recsys.feature.release=" + e.get("PROBE_FEATURE_RELEASE"));
    }

    private byte[] enable(String version) {
        return ("""
                {"commandId":"%s","expectedVersion":"%s","action":"APPLY","changes":{"enabled":true,"layers":[]}}
                """).formatted(UUID.randomUUID(), version).getBytes(StandardCharsets.UTF_8);
    }

    @Test void requiresAllMountedMembersAndActualPredictions() throws Exception {
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        var db = new JdbcTemplate(ds);
        for (String file : List.of("V001__experiment_version.sql", "V002__rank_admission.sql")) {
            db.execute(new ClassPathResource("db/experiment-version/" + file).getContentAsString(StandardCharsets.UTF_8));
        }
        db.update("insert into experiment_membership values('local48',gen_random_uuid(),array['a','b'],1,9999999999999,60000)");
        member("a", true).run(a -> {
            assertThat(a).hasNotFailed();
            var first = a.getBean(ExperimentAuthority.class);
            String initial = first.loaded().version();
            assertThat(a.getBean(RankRouter.class).evidenceEnabled()).isFalse();
            assertThat(a.getBean(RankAdmission.class).status()).isEqualTo("READY");
            // 新建域默认为只读。只在本测试的临时库开启命令，防止把禁写误判为探针拦截。
            assertThatThrownBy(() -> first.submit(enable(initial))).isInstanceOf(PublicHttpException.class)
                    .hasMessageContaining("403");
            assertThat(db.update("update experiment_head set writable=true where scope='local48'")).isOne();
            assertThatThrownBy(() -> first.submit(enable(initial))).isInstanceOf(PublicHttpException.class)
                    .hasMessageContaining("409");
            member("b", false).run(b -> {
                assertThat(b).hasNotFailed();
                assertThat(b.getBean(RankAdmission.class).status()).isEqualTo("READY");
                assertThat(b.getBean(OnnxRankService.class)).isNotSameAs(a.getBean(OnnxRankService.class));
                var current = first.submit(enable(initial));
                first.refresh();
                var second = b.getBean(ExperimentAuthority.class);
                second.refresh();
                assertThat(second.loaded().version()).isEqualTo(current.version());
                assertThat(first.readiness(null).get("complete")).isEqualTo(true);
                // 探针和心跳不能冒充在线执行；单独运行隔离请求并冻结其真实计数。
                assertThat(((ServingSnapshot) first.readiness(null).get("execution")).requested()).isZero();
                var window = a.getBean(ServingWindow.class);
                var redis = a.getBean(StringRedisTemplate.class);
                var props = new RecallProperties();
                props.getParallel().setTotalTimeoutMs(2000);
                props.getParallel().setTimeoutMs(1800);
                var hot = new HotRecaller(redis,mock(ItemCatalogReader.class),props);
                var cf = new UserCfRecaller(redis,props);
                hot.bindRelease(System.getenv("PROBE_FEATURE_RELEASE"),"v2");
                cf.bindRelease(System.getenv("PROBE_FEATURE_RELEASE"),"v2");
                var pool = new RecallExecution(props,new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
                try {
                    var recall = new MultiChannelRecallService(List.of(hot,cf),props,null,null,pool);
                    for (long user=6; user<=25; user++) {
                        var explain = new RecallExplain();
                        var items = recall.recall(new RecallContext(user,200,"home",List.of(),Map.of(),explain));
                        assertThat(items).isNotEmpty();
                        window.recall(explain,items);
                        var outcome = a.getBean(RankRouter.class).rankWithEvidence(user,List.of(1L,2L,3L,4L,5L),"home","onnx");
                        assertThat(outcome.served()).isEqualTo("onnx");
                        window.rank(outcome);
                    }
                } finally { pool.close(); }
                var status = first.readiness(null);
                assertThat((java.util.List<?>)status.get("members")).hasSize(2)
                        .allMatch(member -> ((com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper.Member)member)
                                .target().equals(current.version()));
                assertThat(first.readiness((long)status.get("asOf"))).doesNotContainKey("execution");
                var result = (ServingSnapshot)status.get("execution");
                assertThat(result.adopted()).isEqualTo(20);
                assertThat(result.ready()).isEqualTo(2);
                assertThat(result.lanes().get("HOT").returned()).isPositive();
                assertThat(result.lanes().get("U2U").returned()).isPositive();
                new com.fasterxml.jackson.databind.ObjectMapper().writeValue(
                        new java.io.File("target/local-serving-snapshot.json"),result);
                assertThat(db.queryForObject("select count(distinct instance) from experiment_rank_probe where status='READY' and version=?",
                        Integer.class, current.version())).isEqualTo(2);
                assertThat(db.queryForObject("select count(*) from experiment_rank_binding", Integer.class)).isOne();
            });
        });
    }
}
