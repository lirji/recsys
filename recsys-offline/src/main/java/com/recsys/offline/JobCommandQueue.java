package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobCommandMapper;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper;
import com.recsys.offline.persistence.mapper.jobs.JobCommandMapper.Command;
import com.recsys.offline.persistence.mapper.jobs.JobCommandMapper.Observation;

import java.util.UUID;

/** 白名单执行器。先可靠领取，再核对运行，最终只在受理编号和持有令牌一致时更新回执。 */
final class JobCommandQueue {
    private final JobDatabase db;
    private final JobCommandMapper mapper;
    private final String scope;
    private final ReleaseAuditJob job;

    JobCommandQueue(JobDatabase db,String scope,ReleaseAuditJob job) {
        this.db=db;
        this.scope=scope;
        this.job=job;
        this.mapper=db.sql.getMapper(JobCommandMapper.class);
    }

    /** 每次触发只处理一条命令，取消通道独立，长巡检不会阻塞取消投递。 */
    String drain(boolean control) {
        Command c=db.tx.execute(s -> mapper.claim(scope,UUID.randomUUID(),control));
        if (c==null) return "EMPTY";
        var prior=mapper.observed(c);
        if (c.requestedRun()!=null && (prior==null || !c.requestedRun().equals(prior.runId()))) {
            return finish(c,"REJECTED",null,ErrorCode.JOB_INVALID_ARGUMENT);
        }
        if (c.reclaimed() && prior!=null && prior.started()) {
            // 上一次可能在业务提交后掉电。只观察原运行，不能因为投递租约到期就隐式发起重算。
            return reconcile(c,prior,ErrorCode.JOB_EXECUTION_FAILED);
        }
        ReleaseAuditJob.Receipt receipt;
        try {
            receipt=job.execute(c.action(),c.planId(),c.expectedVersion(),"command/"+c.commandId());
        } catch (Exception failure) {
            var safe=JobFailures.publicFailure(failure);
            Observation current=mapper.observed(c);
            if (current!=null && current.started()) return reconcile(c,current,safe.errorCode());
            boolean invalid=safe.errorCode()==ErrorCode.JOB_INVALID_ARGUMENT || safe.errorCode()==ErrorCode.JOB_ALREADY_RUNNING;
            return finish(c,invalid ? "REJECTED":"PAUSED",current==null?null:current.runId(),safe.errorCode());
        }
        return completed(c,receipt.runId(),receipt.baseReady());
    }

    /** 命令成功只表示处理完成。预检和取消没有质量结论，巡检未达标须保留原因。 */
    private String completed(Command command,UUID runId,Boolean baseReady) {
        return finish(command,"SUCCEEDED",runId,
                Boolean.FALSE.equals(baseReady)?ErrorCode.JOB_DATA_QUALITY_INCOMPLETE:null);
    }

    private String reconcile(Command command,Observation status,ErrorCode code) {
        if ("SUCCEEDED".equals(status.state())) {
            // 回执丢失期间证据可能已过期。按原运行重新核验基础项，不重算，也不借用其他版本。
            boolean ready=db.sql.getMapper(ReleaseQualityMapper.class).baseReady(status.runId());
            return completed(command,status.runId(),ready);
        }
        if ("CANCELLED".equals(status.state())) return finish(command,"REJECTED",status.runId(),ErrorCode.JOB_INTERRUPTED);
        // 当前仍有持有者时不猜终态，保留命令进入下一次到期对账。
        if (status.active()) throw new PublicErrorException(ErrorCode.JOB_ALREADY_RUNNING);
        return finish(command,"PAUSED",status.runId(),code);
    }

    private String finish(Command c,String state,UUID id,ErrorCode reason) {
        db.tx.executeWithoutResult(s -> {
            if (mapper.finish(c,state,id,reason==null?null:reason.code())!=1) {
                throw new PublicErrorException(ErrorCode.JOB_LOCK_UNAVAILABLE);
            }
        });
        return state;
    }
}
