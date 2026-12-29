package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** XXL-JOB 仅能触发已登记的固定摘要，不允许拼接 CLI 或隐式重跑失败任务。 */
public final class OfflineJobHandler {
    private final ReleaseAuditJob job;

    public OfflineJobHandler(ReleaseAuditJob job) { this.job = job; }

    /** 同步等待状态事务提交，必需项被阻断时保留质量报告并向调度中心回报失败。 */
    @XxlJob("recsysReleaseAudit")
    public void audit() {
        try {
            var pin = XxlJobHelper.getJobParam();
            require(pin != null && pin.matches("[0-9a-f]{64}") && XxlJobHelper.getShardTotal()==1);
            var receipt = job.execute("RUN",pin,0,"xxl/"+XxlJobHelper.getJobId()+"/"+XxlJobHelper.getLogId());
            if (!Boolean.TRUE.equals(receipt.baseReady())) {
                XxlJobHelper.handleFail(ErrorCode.JOB_DATA_QUALITY_INCOMPLETE.code()+" run="+receipt.runId());
            } else {
                XxlJobHelper.handleSuccess("run="+receipt.runId()+" blocked="+receipt.blocked());
            }
        } catch (Exception failure) {
            XxlJobHelper.handleFail(JobFailures.publicFailure(failure).errorCode().code());
        }
    }

    /** 单独巡检已到期的最近结论。晋级本身不依赖本次巡检是否及时运行。 */
    @XxlJob("recsysQualityExpiry")
    public void expire() {
        try {
            require(XxlJobHelper.getJobParam()==null || XxlJobHelper.getJobParam().isBlank());
            XxlJobHelper.handleSuccess("opened="+job.expireAlerts());
        } catch (Exception failure) {
            XxlJobHelper.handleFail(JobFailures.publicFailure(failure).errorCode().code());
        }
    }
}
