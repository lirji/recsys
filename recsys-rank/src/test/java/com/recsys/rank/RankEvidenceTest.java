package com.recsys.rank;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 在同一个发布实例中核对试点启用、模型真实推理及缺模型回退。 */
class RankEvidenceTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ContentService.class, () -> mock(ContentService.class))
            .withBean(FeatureService.class, () -> mock(FeatureService.class))
            .withBean(RuleRankService.class, () -> mock(RuleRankService.class))
            .withUserConfiguration(OnnxRankService.class, RankRouter.class);

    @Test void pilotFallbackRetainsRequestedArm() {
        runner.withPropertyValues("recsys.rank.evidence-enabled=true","recsys.rank.evidence-build=b3",
                "recsys.rank.onnx-model-path=classpath:absent.onnx").run(c -> {
            assertThat(c).hasSingleBean(OnnxRankService.class);
            var router=c.getBean(RankRouter.class);
            assertThat(router.evidenceEnabled()).isTrue();
            var fallback=router.rankWithEvidence(1,List.of(1L),"home","onnx");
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

    @Test void pilotServesBothArmsWhenModelAvailable(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        // 有业务模型时保留原 classpath 测试，否则用隔离模型覆盖旧路径，不再静默跳过。
        var pilot = runner.withPropertyValues("recsys.rank.evidence-enabled=true");
        if (getClass().getResource("/model/model.onnx") == null) {
            var file = java.nio.file.Files.write(dir.resolve("fixture.onnx"),
                    java.util.Base64.getDecoder().decode(ServingBundleTest.model()));
            pilot = pilot.withPropertyValues("recsys.rank.onnx-model-path=" + file);
        }
        pilot.run(c -> {
            var router=c.getBean(RankRouter.class);
            var actual=router.rankWithEvidence(1,List.of(1L,2L),"home","onnx");
            assertThat(actual.items()).hasSize(2);
            assertThat(actual.served()).isEqualTo("onnx");
            assertThat(actual.artifact()).matches("[a-f0-9]{64}");
            assertThat(router.rankWithEvidence(1,List.of(1L),"home","v1").served()).isEqualTo("rule");
        });
    }
}
