package com.recsys.rank;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 自建 ONNX MatMul 探针，输出第一列物品热度。无训练文件时也必须实际推理。 */
class ServingBundleTest {
    private static final String WRONG_DIM = "CAg6aQoXCgVpbnB1dAoBVxIDY3RyIgZNYXRNdWwSBXByb2JlKhsIBAgBEAEiEAAAgD8AAAAAAAAAAAAAAABCAVdaFQoFaW5wdXQSDAoKCAESBgoACgIIBGITCgNjdHISDAoKCAESBgoACgIIAUIECgAQDQ==";
    private static final String NAN = "CAg6bQoXCgVpbnB1dAoBVxIDY3RyIgZNYXRNdWwSBXByb2JlKh8IBQgBEAEiFAAAwH8AAAAAAAAAAAAAAAAAAAAAQgFXWhUKBWlucHV0EgwKCggBEgYKAAoCCAViEwoDY3RyEgwKCggBEgYKAAoCCAFCBAoAEA0=";
    @TempDir Path root;
    private final FeatureService features = mock(FeatureService.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ContentService.class, () -> mock(ContentService.class))
            .withBean(FeatureService.class, () -> features)
            .withBean(RuleRankService.class, () -> mock(RuleRankService.class))
            .withUserConfiguration(OnnxRankService.class, RankRouter.class);

    static String model() throws Exception {
        try (var input = ServingBundleTest.class.getResourceAsStream("/ctr-probe.base64")) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim();
        }
    }

    private static String digest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private ApplicationContextRunner bundle(String model) throws Exception {
        Path dir = Files.createDirectories(root.resolve("model"));
        byte[] raw = Base64.getDecoder().decode(model);
        Files.write(dir.resolve("model.onnx"), raw);
        byte[] order = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(FeatureAssembler.FEATURE_ORDER);
        Files.write(dir.resolve("feature_order.json"), order);
        String json = """
                {"schemaVersion":1,"host":"rec-engine","bundleId":"fixture-v1","scope":"isolated",
                 "datasetId":"fixture","featureVersion":"dense5","vectorVersion":"none","codeRevision":"test",
                 "strategies":[{"code":"onnx","required":true,"probeRef":"rank-test","files":[
                 {"path":"model/model.onnx","sha256":"%s"},{"path":"model/feature_order.json","sha256":"%s"}]}]}
                """.formatted(digest(raw), digest(order));
        Path manifest = Files.writeString(root.resolve("manifest.json"), json);
        return runner.withPropertyValues("recsys.rank.onnx-bundle-dir=" + root,
                "recsys.rank.onnx-bundle-sha256=" + digest(Files.readAllBytes(manifest)));
    }

    @Test void servesExperimentWithoutEnablingCollection() throws Exception {
        var ids = List.of(1L, 2L);
        when(features.itemFeatures(ids)).thenReturn(Map.of(1L, Map.of("item_pop_norm", .25),
                2L, Map.of("item_pop_norm", .75)));
        var context = bundle(model());
        String expected = digest(Files.readAllBytes(root.resolve("model/model.onnx")));
        context.run(c -> {
            var router = c.getBean(RankRouter.class);
            assertThat(router.evidenceEnabled()).isFalse();
            var result = router.rankWithEvidence(1, ids, "home", "onnx");
            assertThat(result.served()).isEqualTo("onnx");
            assertThat(result.artifact()).isEqualTo(expected);
            assertThat(result.items()).extracting(i -> i.score()).containsExactly(.75, .25);
            assertThat(router.rankWithEvidence(1, ids, "home", "v1").served()).isEqualTo("rule");
        });
    }

    private void rejects(ApplicationContextRunner context) {
        context.withPropertyValues("recsys.rank.strategy=onnx").run(c -> {
            var router = c.getBean(RankRouter.class);
            assertThat(router.activeStrategyReady()).isFalse();
            assertThat(router.rankWithEvidence(1, List.of(1L), "home", "onnx").reason()).isEqualTo("not_ready");
        });
    }

    @Test void composeEnvironmentActivatesBundleWithRuleDefault() throws Exception {
        bundle(model());
        String sha = digest(Files.readAllBytes(root.resolve("manifest.json")));
        runner.withInitializer(ctx -> {
            var env = ctx.getEnvironment();
            env.getPropertySources().addFirst(new org.springframework.core.env.SystemEnvironmentPropertySource(
                    "systemEnvironment", Map.of("RECSYS_RANK_ONNXBUNDLEDIR", root.toString(),
                            "RECSYS_RANK_ONNXBUNDLESHA256", sha)));
            org.springframework.boot.context.properties.source.ConfigurationPropertySources.attach(env);
        }).run(c -> {
            assertThat(c.getBean(OnnxRankService.class).isReady()).isTrue();
            assertThat(c.getBean(RankProperties.class).getStrategy()).isEqualTo("v1");
        });
    }

    @Test void rejectsInvalidRuntimeContracts() throws Exception {
        rejects(bundle(WRONG_DIM));
        rejects(bundle(NAN));
    }

    @Test void rejectsReplacedFilesEvenWithValidLegacyModel() throws Exception {
        var context = bundle(model()).withPropertyValues("recsys.rank.onnx-model-path=" + root.resolve("model/model.onnx"));
        Files.writeString(root.resolve("model/feature_order.json"), "[]");
        rejects(context);
        rejects(bundle(model()).withPropertyValues("recsys.rank.onnx-bundle-sha256=" + "0".repeat(64)));
    }

    @Test void missingFileAndSymlinkAreRejected() throws Exception {
        var context = bundle(model());
        Path order = root.resolve("model/feature_order.json");
        Path copy = Files.move(order, root.resolve("copy.json"));
        rejects(context);
        Files.createSymbolicLink(order, copy);
        rejects(context);
    }

    @Test void rejectsUntrustedManifestAndDuplicateKeys() throws Exception {
        var context = bundle(model());
        Path manifest = root.resolve("manifest.json");
        String original = Files.readString(manifest);
        for (String invalid : List.of(original.replace("rec-engine", "ad-serving"),
                original.replace("model/model.onnx", "../model.onnx"),
                original.replace("model/feature_order.json", "model/model.onnx"),
                original.replaceFirst("[{]", "{\"host\":\"other\","),
                original + "{}")) {
            Files.writeString(manifest, invalid);
            rejects(context.withPropertyValues("recsys.rank.onnx-bundle-sha256=" + digest(Files.readAllBytes(manifest))));
        }
    }
}
