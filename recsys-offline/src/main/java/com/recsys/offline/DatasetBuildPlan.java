package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Plan;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 首批迁移只核验冻结目录与行为。与完整推荐构建、发布巡检使用不同的计划身份。 */
record DatasetBuildPlan(int schemaVersion, String pipeline, String scope, long businessWindow,
                        long cutoff, String datasetId, int revision) {
    /** 与巡检共用固定目录、文件摘要和严格 JSON 契约，不接受路径或任意步骤。 */
    static DatasetBuildPlan read(Path directory, String id, String scope) {
        try {
            var plan = ReleaseAuditPlan.JSON.readValue(ReleaseAuditPlan.bytes(directory, id), DatasetBuildPlan.class);
            require(plan.schemaVersion == 1 && "DATASET_CHECK".equals(plan.pipeline)
                    && scope.matches("[a-zA-Z0-9_-]{1,48}") && scope.equals(plan.scope)
                    && plan.datasetId.matches("[0-9a-f]{64}") && plan.revision > 0
                    && plan.cutoff > 0 && plan.cutoff <= 253402300799L && plan.businessWindow >= plan.cutoff);
            return plan;
        } catch (Exception failure) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, failure);
        }
    }

    /** 输入身份不受 JSON 排版影响，变更分片或核验协议时须升级版本。 */
    Plan key(String id) {
        String identity = String.join("|", "v1", pipeline, scope, datasetId, Long.toString(cutoff));
        return new Plan(id, scope, pipeline, businessWindow, datasetId,
                JobRunService.hash(identity.getBytes(StandardCharsets.UTF_8)), revision);
    }
}
