package com.recsys.ad;

import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 隔离验证候选包、固定样本误差和失败回退。无外部制品时仍验证关闭和缺件行为。 */
class DfmCvrServiceTest {

    private DfmCvrService service(AdProperties props) {
        FeatureService fs = mock(FeatureService.class);
        when(fs.userFeatures(anyLong())).thenReturn(Map.of());
        when(fs.itemFeatures(anyCollection())).thenReturn(Map.of());
        ContentService cs = mock(ContentService.class);
        when(cs.findByIds(anyList())).thenReturn(Map.of());
        DfmCvrService svc = new DfmCvrService(fs, cs, props);
        svc.load();   // 包内可直接触发 @PostConstruct 逻辑(单测无 Spring 容器)
        return svc;
    }

    @Test void disabledNeverActivatesClasspathModel() {
        var service = service(new AdProperties());
        assertFalse(service.isReady());
        assertTrue(service.pcvr(42, List.of(1L)).isEmpty());
    }

    /** 通过隔离训练脚本传入候选目录。固定摘要下逐项验证缺件、混版和合成包上线阻断。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "dfm.test.bundle", matches = ".+")
    void isolatedCandidateProbeAndDeploymentGate() throws Exception {
        Path directory = Path.of(System.getProperty("dfm.test.bundle"));
        var props = new AdProperties();
        var cfg = props.getCvr();
        cfg.setEnabled(true);
        Path manifest = directory.resolve("manifest.json");
        cfg.setManifestPath(manifest.toString());
        cfg.setManifestSha256(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(manifest))));
        cfg.setModelPath(directory.resolve("model_dfm_cvr.onnx").toString());
        cfg.setSchemaPath(directory.resolve("dfm_cvr_schema.json").toString());
        cfg.setVocabPath(directory.resolve("dfm_cvr_category_vocab.json").toString());
        DfmCvrService.verifyCandidate(cfg);
        if (new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest.toFile()).path("mode").asText().equals("SYNTHETIC")) {
            assertFalse(service(props).isReady());
        } else {
            var approved = service(props);
            try {
                assertTrue(approved.isReady());
                assertEquals(3, approved.pcvr(42, List.of(1L, 2L, 3L)).size());
            } finally {
                approved.close();
            }
        }
        cfg.setVocabPath(cfg.getSchemaPath());
        assertThrows(IllegalStateException.class, () -> DfmCvrService.verifyCandidate(cfg));
        cfg.setManifestSha256("0".repeat(64));
        assertThrows(IllegalStateException.class, () -> DfmCvrService.verifyCandidate(cfg));
    }

    @Test
    void degradation_missingModel_notReady_emptyMap() {
        AdProperties props = new AdProperties();
        props.getCvr().setEnabled(true);
        props.getCvr().setModelPath("classpath:model/__nonexistent_dfm__.onnx");
        DfmCvrService svc = service(props);
        assertFalse(svc.isReady(), "模型缺失 → 未就绪");
        assertTrue(svc.pcvr(1L, List.of(1L, 2L)).isEmpty(), "未就绪 → 空 map(调用方保留复用头 pCVR)");
    }

    @Test
    void emptyOrNullCandidates_emptyMap() {
        DfmCvrService svc = service(new AdProperties());
        assertTrue(svc.pcvr(1L, List.of()).isEmpty());
        assertTrue(svc.pcvr(1L, null).isEmpty());
    }
}
