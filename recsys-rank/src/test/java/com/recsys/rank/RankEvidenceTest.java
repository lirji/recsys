package com.recsys.rank;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 在同一个发布实例中核对试点启用、模型真实推理及缺模型回退。 */
class RankEvidenceTest {
    private static final List<Long> CANDIDATES = List.of(1L, 2L);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ContentService.class, () -> mock(ContentService.class))
            .withBean(FeatureService.class, RankEvidenceTest::fixedFeatures)
            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(RuleRankService.class, OnnxRankService.class, RankRouter.class);

    /** 缺包和可用模型都用同一批用户、候选及五维输入，避免降级对照发生漂移。 */
    private static FeatureService fixedFeatures() {
        var features = mock(FeatureService.class);
        when(features.itemFeatures(CANDIDATES)).thenReturn(Map.of(
                1L, Map.of("item_pop_norm", .1, "item_avg_rating", 1.),
                2L, Map.of("item_pop_norm", .9, "item_avg_rating", 5.)));
        return features;
    }

    @Test void pilotFallbackRetainsRequestedArm() {
        runner.withPropertyValues("recsys.rank.evidence-enabled=true","recsys.rank.evidence-build=b3",
                "recsys.rank.onnx-model-path=classpath:absent.onnx").run(c -> {
            assertThat(c).hasSingleBean(OnnxRankService.class);
            var router=c.getBean(RankRouter.class);
            assertThat(router.evidenceEnabled()).isTrue();
            var rule = router.rankWithEvidence(1, CANDIDATES, "home", "v1");
            var fallback = router.rankWithEvidence(1, CANDIDATES, "home", "onnx");
            assertThat(fallback.items()).hasSize(2).isEqualTo(rule.items());
            assertThat(fallback.requested()).isEqualTo("onnx");
            assertThat(fallback.served()).isEqualTo("rule");
            assertThat(fallback.reason()).isEqualTo("not_ready");
            assertThat(fallback.artifact()).isEqualTo("b3");
        });
    }

    @Test void defaultDoesNotLoadModel() {
        new ApplicationContextRunner().withUserConfiguration(OnnxRankService.class)
                .run(c -> assertThat(c).doesNotHaveBean(OnnxRankService.class));
    }

    /** 明确指定外部模型时必须核对外部摘要，缺文件不得悄悄换成夹具。 */
    @Test void pilotServesBothArmsWhenModelAvailable(@TempDir Path dir) throws Exception {
        var pilot = runner.withPropertyValues("recsys.rank.evidence-enabled=true", "recsys.rank.evidence-build=b3");
        String external = System.getProperty("probe.rankModel");
        String pin = System.getProperty("probe.rankSha256");
        if (external != null || pin != null) {
            assertThat(pin).matches("[a-f0-9]{64}");
            assertThat(external).isNotBlank();
            assertThat(Path.of(external)).isRegularFile();
            pilot = pilot.withPropertyValues("recsys.rank.onnx-model-path=" + external);
        } else if (getClass().getResource("/model/model.onnx") == null) {
            var file = Files.write(dir.resolve("fixture.onnx"), Base64.getDecoder().decode(ServingBundleTest.model()));
            pilot = pilot.withPropertyValues("recsys.rank.onnx-model-path=" + file);
        }
        pilot.run(c -> {
            var router = c.getBean(RankRouter.class);
            var features = c.getBean(FeatureService.class);
            var metrics = c.getBean(SimpleMeterRegistry.class);
            var rule = router.rankWithEvidence(1, CANDIDATES, "home", "v1");
            assertThat(rule).extracting("requested", "served", "reason", "artifact")
                    .containsExactly("v1", "rule", "ok", "b3");
            var actual = router.rankWithEvidence(1, CANDIDATES, "home", "onnx");
            assertThat(actual).extracting("requested", "served", "reason").containsExactly("onnx", "onnx", "ok");
            assertThat(actual.artifact()).matches("[a-f0-9]{64}");
            if (pin != null) assertThat(actual.artifact()).isEqualTo(pin);
            assertThat(actual.items()).hasSize(2).allMatch(i -> Double.isFinite(i.score()));
            assertThat(actual.items()).usingRecursiveFieldByFieldElementComparatorIgnoringFields("score")
                    .containsExactlyInAnyOrderElementsOf(rule.items());
            assertThat(actual.items().getFirst().score()).isGreaterThan(actual.items().getLast().score());

            assertThat(router.preview(1, CANDIDATES, "home", "onnx")).isEqualTo(actual);

            // 第一次只让模型读取失败，第二次连规则也失败。异常没有 Decision，须独立保留在分母。
            when(features.userFeatures(1)).thenThrow(new IllegalStateException("model"))
                    .thenReturn(Map.of()).thenThrow(new IllegalStateException("both"));
            var fallback = router.rankWithEvidence(1, CANDIDATES, "home", "onnx");
            assertThat(fallback).extracting("requested", "served", "reason", "artifact")
                    .containsExactly("onnx", "rule", "empty", "b3");
            assertThat(fallback.items()).isEqualTo(rule.items());
            assertThatThrownBy(() -> router.rankWithEvidence(1, CANDIDATES, "home", "onnx"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("both");
            assertThat(metrics.get("recsys.rank").tag("requested", "onnx").counters())
                    .hasSize(2).allMatch(counter -> counter.count() == 1);
        });
    }
}
