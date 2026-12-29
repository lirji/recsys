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

    /** 业务命令和取消命令使用独立任务编号，均不接受外部参数。 */
    @XxlJob("recsysJobCommands")
    public void commands() { drain(false); }

    /** 即使计划执行时间较长，取消也能在下一分区前生效。 */
    @XxlJob("recsysJobControl")
    public void control() { drain(true); }

    private void drain(boolean control) {
        try {
            require(XxlJobHelper.getJobParam()==null || XxlJobHelper.getJobParam().isBlank());
            String state=job.drain(control);
            if ("SUCCEEDED".equals(state) || "EMPTY".equals(state)) XxlJobHelper.handleSuccess(state);
            else XxlJobHelper.handleFail(state);
        } catch (Exception failure) {
            XxlJobHelper.handleFail(JobFailures.publicFailure(failure).errorCode().code());
        }
    }

    /** 模拟执行只允许空参数领取已经审核的快照，不向调度中心开放导入入口。 */
    @XxlJob("recsysAdSimulation")
    public void simulation() {
        try {
            require(XxlJobHelper.getJobParam()==null || XxlJobHelper.getJobParam().isBlank());
            XxlJobHelper.handleSuccess("simulation="+AdSimulationJob.drain());
        } catch(Exception failure) {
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
