package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.ConversionInboxMapper;
import com.recsys.ad.persistence.model.ConversionInboxRows.*;
import com.recsys.common.ad.pilot.PilotConversions.*;
import com.recsys.common.ad.pilot.PilotFinance.Page;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

import static com.recsys.ad.trade.PilotStore.*;

/** 独立业务结果的接收与触点归因。无归因仍保留业务事实，只有原可见 CPA 资格能够产生收费。 */
public final class ConversionAttributionService implements Inbox {
    private static final Logger LOG=LoggerFactory.getLogger(ConversionAttributionService.class);
    private static final long DAY=86400000L;
    private final PilotSettlement payments;
    private final PilotStore store;
    private final ConversionInboxMapper sql;
    private final TrialAssignmentService trials;

    /** 广告库作为唯一原号、业务效果和消费资格的仲裁者。 */
    public ConversionAttributionService(PilotSettlement payments,TrialAssignmentService trials) {
        this.payments=payments;
        this.trials=trials;
        store=payments.store;
        sql=store.sessions.getMapper(ConversionInboxMapper.class);
    }

    private Grant grant(Client peer) {
        require(peer!=null && key(peer.source()) && peer.advertiserId()>0 && key(peer.organization()) && hash(peer.certificateSha()));
        Grant g=sql.grant(store.scope,peer.source());
        require(g!=null && g.advertiserId()==peer.advertiserId() && g.organization().equals(peer.organization())
                && g.certificateSha().equals(peer.certificateSha()) && g.reading());
        return g;
    }

    /** 先持久受理，再单独尝试原资格。后半失败仍能回查受理记录并按原号恢复。 */
    @Override public Receipt receive(Client peer,UUID id,Request request) {
        input(id!=null && request!=null && hash(request.orderRef()) && hash(request.subjectRef())
                && (request.orderLineRef()==null || hash(request.orderLineRef()))
                && "CNY".equals(request.currency()) && "PURCHASE".equals(request.objective()) && request.occurredAt()>0);
        boolean adjust=request.adjustment()!=null;
        input(adjust==(request.adjustsEventId()!=null) && !id.equals(request.adjustsEventId())
                && (!adjust || request.deliveryProof()==null));
        long value=amount(request.value());
        input(request.adjustment()!=Adjustment.CANCEL || value==0);
        var alias=store.tx.execute(tx->{
            Grant g=grant(peer);
            require(g.objective().equals(request.objective()));
            var line=Objects.toString(request.orderLineRef(),"ORDER");
            var business=digest(List.of("order-v1",store.scope,g.advertiserId(),request.orderRef(),line,request.objective()));
            var effectKey=adjust?digest(List.of("adjust-v1",business,g.source(),request.adjustsEventId(),request.adjustment(),
                    request.occurredAt())):business;
            var intent=digest(List.of("outcome-v1",effectKey,request.subjectRef(),request.occurredAt(),value,
                    Objects.toString(request.deliveryProof(),"NONE")));
            var prior=sql.original(store.scope,g.source(),id.toString());
            if(prior!=null) {
                match(intent.equals(prior.intent()));
                return prior;
            }
            require(g.accepting());
            long now=payments.clock.getAsLong();
            input(request.occurredAt()<=now && now-request.occurredAt()<=30*DAY);
            String proof=request.deliveryProof()==null?null:request.deliveryProof().toString();
            if(proof!=null) {
                var q=payments.sql.get(store.scope,proof,false);
                require(q==null || q.advertiserId()==g.advertiserId() && q.subject().equals(request.subjectRef()));
            }
            var e=new Effect(store.scope,effectKey,UUID.randomUUID().toString(),g.advertiserId(),g.source(),id.toString(),
                    business,intent,request.subjectRef(),request.objective(),proof,
                    adjust?request.adjustsEventId().toString():null,adjust?request.adjustment().name():null,
                    value,request.occurredAt(),now,"PENDING","WAITING","RECEIVED",0,now);
            boolean duplicate=sql.insert(e)==0;
            if(duplicate) {
                Effect main=sql.effect(store.scope,effectKey,false);
                match(main!=null && main.intent().equals(intent));
            }
            sql.bind(new Alias(store.scope,g.source(),id.toString(),effectKey,intent,duplicate,now));
            var result=sql.original(store.scope,g.source(),id.toString());
            match(result!=null && result.intent().equals(intent) && result.effectId().equals(effectKey));
            return result;
        });
        Objects.requireNonNull(alias);
        advance(alias.effectId());
        return query(peer,id);
    }

    private static long amount(String amount) {
        input(amount!=null);
        return amount.matches("0(?:\\.0{1,6})?")?0:FinanceLedger.parse(amount);
    }

    /** 同一来源原号重查，查询不能触发扣款。 */
    @Override public Receipt query(Client peer,UUID id) {
        input(id!=null);
        var g=grant(peer);
        var alias=sql.original(store.scope,g.source(),id.toString());
        if(alias==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        var e=sql.effect(store.scope,alias.effectId(),false);
        require(e!=null && g.advertiserId()==e.advertiserId());
        return new Receipt(id,alias.duplicate()?"DUPLICATE":"ACCEPTED",e.attribution(),e.settlement(),e.nextMs());
    }

    /** 独立采集专用的成熟水位，不从有触点转化自动构造阴性或补控制组结果。 */
    @Override public void observe(Client peer,UUID id,Outcome row) {
        input(row!=null && id!=null);
        var g=grant(peer);
        require(g.independent() && g.accepting() && trials!=null && g.objective().equals(row.objective()));
        trials.observe(g.source(),g.advertiserId(),g.objective(),new TrialAssignmentService.Observation(
                row.trial(),row.subjectRef(),id,row.positive(),row.occurredAt(),row.watermarkAt(),row.evidenceSha()));
    }

    /** 原调整尚未到达、回传先于可见时退避。关新来源后仍核对已受理事项。 */
    public int drain(int limit) {
        input(limit>=1 && limit<=100);
        int done=0;
        for(String key:sql.pending(store.scope,payments.clock.getAsLong(),limit)) if(advance(key)) done++;
        return done;
    }

    private boolean advance(String key) {
        try {
            return Boolean.TRUE.equals(store.tx.execute(tx->{
                var e=sql.effect(store.scope,key,true);
                long now=payments.clock.getAsLong();
                if(e==null || e.nextMs()==null || e.nextMs()>now) return false;
                var decision=e.originalId()==null?attribute(e,now):link(e,now);
                changed(sql.mark(e,decision.attribution(),decision.settlement(),decision.reason(),decision.next()));
                return decision.next()==null;
            }));
        } catch(RuntimeException uncertain) {
            LOG.warn("conversion reconciliation pending type={}",uncertain.getClass().getSimpleName());
            return false;
        }
    }

    private record Decision(String attribution,String settlement,String reason,Long next) {}

    private Decision attribute(Effect e,long now) {
        if(e.deliveryRef()==null) return new Decision("NO_TOUCH","NONE","NO_PROOF",null);
        var q=payments.sql.get(store.scope,e.deliveryRef(),true);
        if(q==null) return await(e,now,e.receivedMs()+300000,"QUALIFICATION");
        if(!q.subject().equals(e.subject()) || q.advertiserId()!=e.advertiserId() || e.occurredMs()<q.issuedMs())
            return new Decision("INVALID","NONE","ORIGIN",null);
        if(!q.charge().equals("CPA")) return new Decision(q.visibleMs()==null?"NO_TOUCH":"MATCHED","NONE","NON_CPA",null);
        if(now>=q.expiresMs() || e.receivedMs()>=q.expiresMs() || e.occurredMs()>=q.expiresMs()) {
            if(q.state().equals("HELD")) payments.finish(q,false,"EXPIRED",now);
            return new Decision("LATE","NONE","WINDOW",null);
        }
        if(q.state().equals("RELEASED")) return new Decision("NO_TOUCH","NONE","RELEASED",null);
        if(q.visibleMs()==null) return await(e,now,q.expiresMs(),"VISIBLE");
        if(q.state().equals("CHARGED")) return new Decision("MATCHED","ALREADY_CHARGED","ONE_QUALIFICATION",null);
        payments.finish(q,true,e.intent(),now);
        return new Decision("MATCHED","CHARGED","QUALIFIED",null);
    }

    private Decision link(Effect e,long now) {
        var alias=sql.original(store.scope,e.source(),e.originalId());
        if(alias==null) return await(e,now,e.receivedMs()+DAY,"ORIGINAL");
        var original=sql.effect(store.scope,alias.effectId(),false);
        if(original==null || original.originalId()!=null || !original.businessKey().equals(e.businessKey())
                || !original.subject().equals(e.subject()) || e.occurredMs()<original.occurredMs())
            return new Decision("INVALID","NONE","ORIGINAL_CONFLICT",null);
        if(original.nextMs()!=null) return await(e,now,e.receivedMs()+DAY,"ORIGINAL_PENDING");
        // 调价、退货与取消只追加业务事实。资金冲正需要独立复核。
        return new Decision("ADJUSTED","CHARGED".equals(original.settlement())?"REVIEW":"NONE","LINKED",null);
    }

    private static Decision await(Effect e,long now,long deadline,String reason) {
        if(e.attempts()>=63 || now>=deadline) return new Decision("LATE","NONE","EXHAUSTED_"+reason,null);
        long delay=e.originalId()==null?Math.min(8000L,500L*(e.attempts()+1)):Math.min(3600000L,1000L<<Math.min(12,e.attempts()));
        return new Decision("PENDING","WAITING",reason,Math.min(deadline,now+delay));
    }

    /** 管理面只给当前广告主脱敏业务状态，不返回订单号、用户、证书或交付引用。 */
    public View detail(long owner,UUID audit) {
        input(owner>0 && audit!=null);
        var row=sql.audit(store.scope,owner,audit.toString());
        if(row==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        return safe(row);
    }

    /** 最长 31 天，使用不含真实顺序号的管理游标。 */
    public Page<View> list(long owner,String cursor,long start,long end,int limit) {
        input(owner>0 && start>0 && end>start && end-start<=31*DAY && limit>0 && limit<=100
                && (cursor==null || cursor.matches("[a-f0-9-]{36}")));
        var rows=sql.page(store.scope,owner,cursor==null?"":cursor,start,end,limit+1);
        return new Page<>(rows.stream().limit(limit).map(ConversionAttributionService::safe).toList(),
                rows.size()>limit?rows.get(limit-1).auditId():null);
    }

    private static View safe(Effect e) {
        String alias=digest(List.of("source",e.scope(),e.source())).substring(0,12);
        return new View(UUID.fromString(e.auditId()),alias,e.objective(),e.adjustment(),"ACCEPTED",e.attribution(),
                e.settlement(),e.reason(),e.occurredMs(),e.receivedMs(),e.nextMs());
    }
}
