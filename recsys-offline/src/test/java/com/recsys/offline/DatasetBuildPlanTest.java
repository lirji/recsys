package com.recsys.offline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 固定旧运行身份，防止向量计划降级后绕过版本检查。 */
class DatasetBuildPlanTest {
    @TempDir Path directory;

    private DatasetBuildPlan read(ObjectNode node) throws Exception {
        byte[] bytes = ReleaseAuditPlan.JSON.writeValueAsBytes(node);
        String id = JobRunService.hash(bytes);
        Files.write(directory.resolve(id + ".json"), bytes);
        return DatasetBuildPlan.read(directory, id, "local");
    }

    @Test void cfPlanDoesNotAcceptVectorFieldsOrDowngrades() throws Exception {
        var plan = ReleaseAuditPlan.JSON.createObjectNode().put("schemaVersion", 3).put("pipeline", "CF_BUILD")
                .put("scope", "local").put("businessWindow", 100).put("cutoff", 90)
                .put("datasetId", "a".repeat(64)).put("revision", 1);
        assertTrue(read(plan).cf());
        assertThrows(PublicErrorException.class, () -> read(plan.put("vectorVersion", "a".repeat(64))));
        plan.remove("vectorVersion");
        assertThrows(PublicErrorException.class, () -> read(plan.put("schemaVersion", 1)));
        assertThrows(PublicErrorException.class, () -> read(plan.put("schemaVersion", 3).put("pipeline", "DATASET_CHECK")));
    }

    @Test void incrementalPlanBindsReleaseRangeAndProjectionWithoutChangingFullPlans() throws Exception {
        var raw = ReleaseAuditPlan.JSON.createObjectNode().put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD")
                .put("scope", "local").put("businessWindow", 100).put("cutoff", 90).put("dimensions", 8)
                .put("datasetId", "a".repeat(64)).put("revision", 2);
        var full = read(raw);
        raw.put("baseRelease", "local:" + java.util.UUID.randomUUID()).put("fromOffset", 1).put("toOffset", 3);
        assertThrows(PublicErrorException.class, () -> read(raw));
        var delta = read(raw.put("schemaVersion", 7));
        assertNotEquals(full.key("id").inputDigest(), delta.key("id").inputDigest());
        var pipeline = new DatasetPipeline("ranking", java.util.List.of(new DatasetPipeline.Node("sample", delta)));
        assertThrows(PublicErrorException.class, () -> pipeline.checkProjection(""));
        pipeline.checkProjection("sample");
        assertNotEquals(delta.key("id").inputDigest(), read(raw.put("toOffset", 4)).key("id").inputDigest());
        assertThrows(PublicErrorException.class, () -> read(raw.put("fromOffset", 4)));
        assertThrows(PublicErrorException.class, () -> read(raw.put("fromOffset", 0)));
        assertThrows(PublicErrorException.class, () -> read(raw.put("fromOffset", 1)
                .put("baseRelease", "other:" + java.util.UUID.randomUUID())));
        raw.remove("baseRelease");
        assertThrows(PublicErrorException.class, () -> read(raw));
    }

    @Test void sampleAndQualityInputsAreStrictlySeparated() throws Exception {
        var raw = ReleaseAuditPlan.JSON.createObjectNode().put("schemaVersion", 5).put("pipeline", "SAMPLE_BUILD")
                .put("scope", "local").put("businessWindow", 100).put("cutoff", 90)
                .put("datasetId", "a".repeat(64)).put("revision", 1);
        assertThrows(PublicErrorException.class, () -> read(raw));
        var basic = read(raw.put("dimensions", 5));
        var extended = read(raw.put("dimensions", 8));
        assertNotEquals(basic.key("id").inputDigest(), extended.key("id").inputDigest());
        raw.put("schemaVersion", 6).put("pipeline", "QUALITY_CHECK").put("vectorPlan", "b".repeat(64))
                .put("indexPlan", "c".repeat(64));
        assertThrows(PublicErrorException.class, () -> read(raw));
        raw.remove("dimensions");
        assertTrue(read(raw).quality());
        assertThrows(PublicErrorException.class, () -> read(raw.put("indexPlan", "b".repeat(64))));
    }

    @Test void oldIdentityAndStrictVectorVersion() throws Exception {
        var dataset = "a".repeat(64);
        var plan = ReleaseAuditPlan.JSON.createObjectNode().put("schemaVersion", 1).put("pipeline", "DATASET_CHECK")
                .put("scope", "local").put("businessWindow", 100).put("cutoff", 90)
                .put("datasetId", dataset).put("revision", 1);
        var old = read(plan);
        var id = "b".repeat(64);
        String identity = "v1|DATASET_CHECK|local|" + dataset + "|90";
        assertEquals(JobRunService.hash(identity.getBytes(StandardCharsets.UTF_8)), old.key(id).inputDigest());
        assertThrows(PublicErrorException.class, () -> read(plan.put("vectorVersion", "none")));
        plan.remove("vectorVersion");
        plan.put("schemaVersion", 2).put("pipeline", "VECTOR_BUILD");
        assertThrows(PublicErrorException.class, () -> read(plan));
        assertThrows(PublicErrorException.class, () -> read(plan.put("vectorVersion", "C".repeat(64))));
        var first = read(plan.put("vectorVersion", "c".repeat(64)));
        var second = read(plan.put("vectorVersion", "d".repeat(64)));
        assertNotEquals(first.key(id).inputDigest(), second.key(id).inputDigest());
        assertThrows(PublicErrorException.class, () -> read(plan.put("outputPath", "/tmp")));
    }
}
