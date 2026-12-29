package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.TrialMapper;
import com.recsys.ad.persistence.model.TrialRows.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.util.*;

import static com.recsys.ad.trade.PilotStore.*;

/** 独立、先分配后投放的随机化试验。任何写入不确定均没有展示和收费资格。 */
public final class TrialAssignmentService {
    private final PilotStore store;
    private final TrialMapper mapper;

    /** 与资格和预算共用 adDb，不走旧的末位采集和计费。 */
    public TrialAssignmentService(PilotStore store) {
        this.store=store;
        mapper=store.sessions.getMapper(TrialMapper.class);
    }

    public record Candidate(String trial,String source,long advertiserId,String subject,UUID id,long adId,
                            String slotDigest,String modelSha,int upliftPpm) {}
    public record Observation(String trial,String subject,UUID id,boolean result,Long occurredMs,
                              long watermarkMs,String evidence) {}
    public enum Arm { TREATMENT, CONTROL, UNKNOWN }
    public record Assignment(Arm arm,long firstMs,long matureMs,boolean validation,int probabilityBps) {}

    /** 先按机会原号回查。落库超时保持未知，禁止上层以默认投放补缺。 */
    public Assignment enter(Candidate candidate) {
        input(candidate!=null && candidate.id()!=null && key(candidate.trial()) && key(candidate.source())
                && candidate.advertiserId()>0 && hash(candidate.subject()) && candidate.adId()>0
                && hash(candidate.slotDigest()) && hash(candidate.modelSha())
                && Math.abs((long)candidate.upliftPpm())<=1000000L);
        try { return store.tx.execute(status->assign(candidate)); }
        catch(PublicErrorException rejected) { throw rejected; }
        catch(RuntimeException unknown) { return new Assignment(Arm.UNKNOWN,0,0,false,0); }
    }

    private Assignment assign(Candidate c) {
        var p=mapper.policy(store.scope,c.trial());
        require(p!=null && p.advertiserId()==c.advertiserId() && p.source().equals(c.source())
                && p.modelSha().equals(c.modelSha()));
        var old=mapper.find(store.scope,c.id().toString());
        String intent=digest(c);
        if(old==null) {
            long now=mapper.now();
            require(p.admission() && now>=p.startMs() && now<p.endMs());
            boolean treatment=draw(p,"assignment",c.subject())<p.treatmentBps();
            boolean validation=draw(p,"validation",c.subject())<p.validationBps();
            mapper.enroll(new Participant(store.scope,c.trial(),c.subject(),treatment,validation,now,
                    Math.addExact(now,p.horizonMs()),c.upliftPpm()));
            // 并发首次入组以数据库唯一键胜者为准。后来的评分不能改变分组、切分或起点。
            var u=mapper.participant(store.scope,c.trial(),c.subject());
            now=mapper.now();
            require(now<u.matureMs() && now<p.endMs());
            mapper.record(new Opportunity(store.scope,c.id().toString(),c.trial(),c.source(),c.advertiserId(),
                    c.subject(),c.adId(),u.treatment(),now,intent));
            old=mapper.find(store.scope,c.id().toString());
        }
        match(old!=null && intent.equals(old.intent()));
        var person=mapper.participant(store.scope,c.trial(),c.subject());
        return new Assignment(person.treatment()?Arm.TREATMENT:Arm.CONTROL,person.firstMs(),person.matureMs(),
                person.validation(),p.treatmentBps());
    }

    /** 在预占所属的同一事务重新确认，过期、停收或控制组的旧回执不能重新签发。 */
    Opportunity forReservation(Candidate c) {
        var p=mapper.policy(store.scope,c.trial());
        require(p!=null && p.admission());
        var op=mapper.find(store.scope,c.id().toString());
        require(op!=null && op.treatment() && digest(c).equals(op.intent()));
        var u=mapper.participant(store.scope,c.trial(),c.subject());
        long now=mapper.now();
        require(now>=op.createdMs() && now<p.endMs() && now<u.matureMs());
        return op;
    }

    /** 独立业务来源必须对两臂提供同一成熟窗的阳性或显式阴性。无记录永远不等于未转化。 */
    public void observe(String trustedSource,long advertiserId,String objective,Observation row) {
        input(row!=null && key(row.trial()) && row.id()!=null && hash(row.subject()) && hash(row.evidence())
                && row.result()==(row.occurredMs()!=null));
        store.tx.executeWithoutResult(tx->{
            var p=mapper.policy(store.scope,row.trial());
            require(p!=null && p.advertiserId()==advertiserId && p.objective().equals(objective)
                    && p.outcomeSource().equals(trustedSource));
            var u=mapper.participant(store.scope,row.trial(),row.subject());
            require(u!=null);
            var id=row.id().toString();
            var prior=mapper.observation(store.scope,trustedSource,id);
            if(prior==null) {
                long now=mapper.now();
                require(p.observation());
                input(row.watermarkMs()>=u.matureMs() && row.watermarkMs()<=now
                        && (!row.result() || row.occurredMs()>=u.firstMs() && row.occurredMs()<u.matureMs()));
                mapper.accept(new Outcome(store.scope,row.trial(),row.subject(),trustedSource,id,row.result(),
                        row.occurredMs(),row.watermarkMs(),row.evidence(),now));
                prior=mapper.observation(store.scope,trustedSource,id);
            }
            match(prior!=null && prior.trial().equals(row.trial()) && prior.subject().equals(row.subject())
                    && prior.result()==row.result() && Objects.equals(prior.occurredMs(),row.occurredMs())
                    && prior.watermarkMs()==row.watermarkMs() && prior.evidence().equals(row.evidence()));
        });
    }

    /** 只输出汇总，缺口与未决交易保留为阻断项。固定输入排序，重复读数一致。 */
    public TrialEvaluation.Report review(String trial,String approvedModel) {
        input(key(trial) && hash(approvedModel));
        var rows=store.tx.execute(tx->{
            Policy p=mapper.policy(store.scope,trial);
            require(p!=null && p.review() && approvedModel.equals(p.modelSha()));
            return new Sample(p,mapper.units(store.scope,trial),mapper.now());
        });
        if(rows==null) throw new PublicErrorException(ErrorCode.SERVICE_UNAVAILABLE);
        return TrialEvaluation.evaluate(rows.policy(),rows.units(),rows.now());
    }

    private record Sample(Policy policy,List<Unit> units,long now) {}

    /** 在不同域独立产生分组与用户级切分。试验版本与盐不可就地修改。 */
    static int draw(Policy p,String purpose,String subject) {
        String bits=digest(List.of("ad-trial-v1",purpose,p.scope(),p.trial(),p.salt(),subject));
        return (int)(Long.parseUnsignedLong(bits.substring(0,12),16)%10000L);
    }
}
