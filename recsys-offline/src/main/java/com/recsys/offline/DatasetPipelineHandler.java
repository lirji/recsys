package com.recsys.offline;

import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Import;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 只在专用 worker 显式绑定管线时装配，不接受动态路径、运行控制或登记指令。 */
@ConditionalOnProperty(name = "JOBS_PIPELINE_SHA256")
@Import({DatasetBuildJob.class, LocalBgeEmbeddingClient.class})
public final class DatasetPipelineHandler {
    private final DatasetBuildJob job;

    public DatasetPipelineHandler(DatasetBuildJob job) { this.job = job; }

    /** 调度成功意味着所有节点均取得并复核成功回执。 */
    @XxlJob("recsysDatasetPipeline")
    public void execute() {
        try {
            require(XxlJobHelper.getShardTotal() == 1 && XxlJobHelper.getShardIndex() == 0);
            String id = XxlJobHelper.getJobParam();
            job.scheduled(id, "xxl/" + XxlJobHelper.getJobId() + "/" + XxlJobHelper.getLogId());
            XxlJobHelper.handleSuccess("pipeline=" + id);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            XxlJobHelper.handleFail(JobFailures.publicFailure(failure).errorCode().code());
        }
    }
}
