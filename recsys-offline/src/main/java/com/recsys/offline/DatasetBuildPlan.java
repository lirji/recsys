package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Plan;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 来源核验、向量、协同过滤与其他索引分别登记。保留旧计划文件和运行身份。 */
record DatasetBuildPlan(int schemaVersion, String pipeline, String scope, long businessWindow,
                        long cutoff, String datasetId, int revision, String vectorVersion, int dimensions,
                        String vectorPlan, String indexPlan, String baseRelease, long fromOffset, long toOffset) {
    boolean incremental() { return schemaVersion == 7; }
    boolean quality() { return schemaVersion == 6; }
    boolean samples() { return schemaVersion == 5 || incremental(); }
    boolean indexes() { return schemaVersion == 4; }
    boolean cf() { return schemaVersion == 3; }
    boolean vectors() { return schemaVersion == 2; }

    /** 与巡检共用固定目录、文件摘要和严格 JSON 契约，不接受路径或任意步骤。 */
    static DatasetBuildPlan read(Path directory, String id, String scope) {
        try {
            var json = ReleaseAuditPlan.JSON;
            var raw = json.readValue(ReleaseAuditPlan.bytes(directory, id), com.fasterxml.jackson.databind.node.ObjectNode.class);
            if (raw.path("schemaVersion").asInt() != 2) {
                require(!raw.has("vectorVersion"));
                raw.put("vectorVersion", "none");
            }
            boolean delta = raw.path("schemaVersion").asInt() == 7;
            if (!delta) {
                require(!raw.has("baseRelease") && !raw.has("fromOffset") && !raw.has("toOffset"));
                raw.put("baseRelease", "none").put("fromOffset", 0).put("toOffset", 0);
            }
            if (!delta && raw.path("schemaVersion").asInt() != 5) {
                require(!raw.has("dimensions"));
                raw.put("dimensions", 0);
            }
            if (raw.path("schemaVersion").asInt() != 6) {
                require(!raw.has("vectorPlan") && !raw.has("indexPlan"));
                raw.put("vectorPlan", "none").put("indexPlan", "none");
            }
            var plan = json.treeToValue(raw, DatasetBuildPlan.class);
            require(((plan.schemaVersion == 1 && "DATASET_CHECK".equals(plan.pipeline))
                    || (plan.quality() && "QUALITY_CHECK".equals(plan.pipeline)
                    && plan.vectorPlan.matches("[0-9a-f]{64}") && plan.indexPlan.matches("[0-9a-f]{64}")
                    && !plan.vectorPlan.equals(plan.indexPlan))
                    || (plan.samples() && "SAMPLE_BUILD".equals(plan.pipeline)
                    && (plan.dimensions == 5 || plan.dimensions == 8))
                    || (plan.indexes() && "INDEX_BUILD".equals(plan.pipeline))
                    || (plan.cf() && "CF_BUILD".equals(plan.pipeline))
                    || (plan.vectors() && "VECTOR_BUILD".equals(plan.pipeline)
                    && plan.vectorVersion.matches("[0-9a-f]{64}")))
                    && scope.matches("[a-zA-Z0-9_-]{1,48}") && scope.equals(plan.scope)
                    && plan.datasetId.matches("[0-9a-f]{64}") && plan.revision > 0
                    && plan.cutoff > 0 && plan.cutoff <= 253402300799L && plan.businessWindow >= plan.cutoff);
            // 修订号从 1 起，位点指向下一条。禁止将空区间、跨域基代或旧版计划解释为增量。
            if (delta) {
                require(plan.samples() && plan.fromOffset > 0 && plan.toOffset > plan.fromOffset
                        && com.recsys.common.constant.FeatureRelease.parse(plan.baseRelease).scope().equals(scope));
            }
            return plan;
        } catch (Exception failure) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, failure);
        }
    }

    /** 输入身份不受 JSON 排版影响，变更分片或核验协议时须升级版本。 */
    Plan key(String id) { return key(id, null); }

    Plan key(String id, String dictionary) {
        require(indexes() ? dictionary != null && dictionary.matches("[0-9a-f]{64}") : dictionary == null);
        String identity = String.join("|", "v1", pipeline, scope, datasetId, Long.toString(cutoff));
        if (vectors()) identity = String.join("|", "v2", pipeline, scope, datasetId, Long.toString(cutoff),
                vectorVersion, "entity-block-128");
        if (cf()) identity = String.join("|", "v3", pipeline, scope, datasetId, Long.toString(cutoff),
                "cf-v1-positive4-recent500-pop1000-top50-block128");
        if (indexes()) identity = String.join("|", "v4", pipeline, scope, datasetId, Long.toString(cutoff),
                "swing-recent500-overlap200-top50-block128", "hot-v2-full-block128", "idf-pg-english-df1-doc512", dictionary);
        if (samples()) identity = String.join("|", "v5", pipeline, scope, datasetId, Long.toString(cutoff),
                Integer.toString(dimensions), FeedbackSampleManifest.POLICY_SHA,
                "time-row-block2048-split80-strict-second-seed42-neg2-seq20");
        if (incremental()) identity = String.join("|", "delta-ratings-v1", identity, baseRelease,
                Long.toString(fromOffset), Long.toString(toOffset));
        if (quality()) identity = String.join("|", "v6", pipeline, scope, datasetId, Long.toString(cutoff),
                vectorPlan, indexPlan, "coverage-v1-items-users-hot");
        return new Plan(id, scope, pipeline, businessWindow, datasetId,
                JobRunService.hash(identity.getBytes(StandardCharsets.UTF_8)), revision);
    }
}
