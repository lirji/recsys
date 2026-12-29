package com.recsys.behavior.personal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.events.BehaviorEventRepository;
import com.recsys.behavior.persistence.mapper.primary.VerifiedReceiptMapper;
import com.recsys.behavior.persistence.mapper.primary.VerifiedReceiptMapper.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalProof;
import com.recsys.common.personal.PersonalStreams;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 受权自然行为。先核对不可变交付，再按曝光号串行，回执、事实和发送义务一次提交。 */
@Service
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class VerifiedReceiptService {
    public enum Kind { VISIBLE, CLICK }
    public enum State { PENDING, COMPLETED, REJECTED }
    public record Evidence(int minRatioBps,int durationMs,boolean visible,boolean focused) {}
    public record Command(UUID id,Kind kind,UUID receiptRef,UUID exposureId,String policyVersion,Evidence evidence) {
        public Command {
            input(id!=null && kind!=null && receiptRef!=null && exposureId!=null && policyVersion!=null
                    && policyVersion.matches("[A-Za-z0-9_.-]{1,64}") && (kind==Kind.VISIBLE)==(evidence!=null));
            if(evidence!=null) input(evidence.durationMs>=0 && evidence.durationMs<=86400000
                    && evidence.minRatioBps>=0 && evidence.minRatioBps<=10000);
        }
        @Override public String toString(){ return "ReceiptCommand[id="+id+",kind="+kind+"]"; }
    }
    public record Reply(String commandId,String receiptId,String exposureId,String policyVersion,Kind kind,
                        State state,boolean qualified,String reasonCode) {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private final PersonalVerifier verifier;
    private final BehaviorEventRepository clicks;
    private final VerifiedReceiptMapper sql;
    private final TransactionTemplate tx;
    private final boolean admission;
    private final boolean verified;

    public VerifiedReceiptService(PersonalVerifier verifier,@org.springframework.lang.Nullable BehaviorEventRepository clicks,
                                  @Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,
                                  @Value("${recsys.behavior.events.capture-enabled:false}") boolean capture,@Value("${recsys.personal.receipts:false}") boolean admission,
                                  @Value("${recsys.personal.verified:false}") boolean verified) {
        if(admission && (!capture || clicks==null)) throw new IllegalArgumentException("受权点击需要可靠行为捕获");
        this.verifier=verifier;
        this.clicks=clicks;
        this.sql=sessions.getMapper(VerifiedReceiptMapper.class);
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(
                sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource()));
        this.tx.setTimeout(5);
        this.admission=admission;
        this.verified=verified;
    }

    /** 原号结果优先，关闭入口后仍可重新鉴权读取旧结果。终端提交策略不同不生成任何新回执。 */
    public Reply submit(PersonalIdentity person,Command c) {
        String id=c.id.toString(),intent=sha(json(c)),exposure=c.exposureId.toString();
        var old=sql.outcome(person,id);
        if(old!=null) return replay(person,old,intent);
        if(!admission) throw denied();
        PersonalProof proof=verify(person,c.exposureId,c.receiptRef);
        if(!proof.policy().version().equals(c.policyVersion)) throw conflict();
        String digest=digest(proof);
        return tx.execute(t->{
            sql.reserve(proof,digest);
            if(!digest.equals(sql.lock(person.scope(),exposure))) throw conflict();
            long now=sql.now();
            if(now<proof.issuedMs()) throw unavailable();
            String rejection=reject(proof,c,now);
            Evidence e=c.evidence;
            var row=new Submit(person,id,UUID.randomUUID().toString(),exposure,c.kind.name(),intent,
                    e==null?null:e.minRatioBps,e==null?null:e.durationMs,e==null?null:e.focused,e==null?null:e.visible,now,rejection);
            boolean fresh=sql.submit(row)==1;
            if(fresh && rejection==null) accept(proof,row);
            var outcome=sql.outcome(person,id);
            if(outcome==null || !intent.equals(outcome.intent()) || !digest.equals(outcome.digest())) throw conflict();
            affected(sql.audit(person,id,"SUBMIT"));
            return reply(outcome,now);
        });
    }

    /** 不暴露其他主体的命令，过期未关联点击不再可用。 */
    public Reply find(PersonalIdentity p,UUID id) {
        var old=sql.outcome(p,id.toString());
        if(old==null) throw missing();
        return replay(p,old,null);
    }

    private Reply replay(PersonalIdentity p,Outcome old,String intent) {
        var proof=verify(p,uuid(old.exposureId()),uuid(old.receiptRef()));
        if(intent!=null && !intent.equals(old.intent()) || !old.digest().equals(digest(proof))) throw conflict();
        return tx.execute(t->{
            var current=sql.outcome(p,old.commandId());
            if(current==null || !current.intent().equals(old.intent()) || !current.digest().equals(old.digest())) throw conflict();
            affected(sql.audit(p,old.commandId(),"READ"));
            return reply(current,sql.now());
        });
    }

    private PersonalProof verify(PersonalIdentity p,UUID exposure,UUID ref) {
        var result=verifier.verify(new PersonalProof.Request(p,exposure,ref));
        if(result==null || !p.equals(result.person()) || !exposure.equals(result.exposureId())
                || !ref.equals(result.receiptRef())) throw unavailable();
        if(!result.measure() || !PersonalStreams.traffic(verified).equals(result.traffic())) throw denied();
        return result;
    }

    /** 资格固定字段摘要不包含可变授权位及当前设备，回查仍需获取当前授权。 */
    private static String digest(PersonalProof proof) {
        var p=proof.person();
        return sha(json(Arrays.asList(p.scope(),p.subject(),p.source(),proof.userId(),proof.deliveryId(),
                proof.operationId(),proof.exposureId(),proof.receiptRef(),proof.itemId(),proof.position(),proof.category(),
                proof.scene(),proof.bucket(),proof.experimentVersion(),proof.requested(),proof.served(),proof.reason(),
                proof.artifact(),proof.traffic(),proof.policy(),proof.issuedMs(),proof.expiresMs(),proof.sessionRef())));
    }

    private static String reject(PersonalProof proof,Command c,long now) {
        if(now>=proof.expiresMs()) return "EXPIRED";
        if(c.kind==Kind.CLICK) return null;
        var e=c.evidence;
        if(!e.visible || !e.focused) return "NOT_FOREGROUND";
        if(e.durationMs>now-proof.issuedMs()) return "INTERVAL_INVALID";
        if(e.minRatioBps<proof.policy().minRatioBps() || e.durationMs<proof.policy().minDurationMs()) return "BELOW_THRESHOLD";
        return null;
    }

    /** 独占曝光行后，早到点击最多一条。满足可见条件时沿用原点击时刻创建可靠行为。 */
    private void accept(PersonalProof proof,Submit row) {
        String scope=row.p().scope();
        String ref=row.exposureId();
        Fact seen=sql.fact(scope,ref,Kind.VISIBLE.name());
        Fact click=sql.fact(scope,ref,Kind.CLICK.name());
        if(Kind.VISIBLE.name().equals(row.kind()) && seen==null) {
            String eventId=UUID.randomUUID().toString();
            seen=new Fact(scope,ref,row.kind(),row.receiptId(),row.now(),row.now(),null,eventId);
            affected(sql.insert(seen));
            affected(sql.emit(visibleEvent(proof,row,eventId)));
        }
        if(Kind.CLICK.name().equals(row.kind()) && click==null) {
            click=new Fact(scope,ref,row.kind(),row.receiptId(),row.now(),null,null,null);
            affected(sql.insert(click));
        }
        if(seen!=null && click!=null && click.acceptedMs()==null) {
            var accepted=clicks.capturePersonalInTransaction(proof,click.observedMs());
            affected(sql.acceptClick(new Fact(scope,ref,click.kind(),click.receiptId(),click.observedMs(),row.now(),
                    accepted.behaviorId(),accepted.eventId())));
        }
    }

    private static Event visibleEvent(PersonalProof p,Submit row,String id) {
        Map<String,Object> payload=new LinkedHashMap<>();
        payload.put("deliveryId",p.deliveryId());payload.put("receiptId",row.receiptId());
        payload.put("policyVersion",p.policy().version());payload.put("experimentVersion",p.experimentVersion());
        payload.put("itemId",Long.toString(p.itemId()));payload.put("position",p.position());
        payload.put("traffic",p.traffic());payload.put("scene",p.scene());
        payload.put("requested",p.requested());payload.put("served",p.served());payload.put("reason",p.reason());
        payload.put("artifact",p.artifact());
        String encoded=json(Map.of("schemaVersion",1,"eventId",id,"sourceId",row.p().source(),
                "scope",row.p().scope(),"aggregateType","VISIBLE","aggregateId",row.exposureId(),"version",1,
                "occurredAt",row.now(),"causationId",row.commandId(),"payload",payload));
        return new Event(id,row.p().scope(),p.traffic(),row.exposureId(),"VISIBLE",encoded);
    }

    private static Reply reply(Outcome row,long now) {
        String rejection=row.rejection();
        if(rejection==null && row.acceptedMs()==null && now>=row.expiresMs()) rejection="EXPIRED";
        State state=rejection!=null?State.REJECTED:row.acceptedMs()!=null?State.COMPLETED:State.PENDING;
        return new Reply(row.commandId(),row.receiptId(),row.exposureId(),row.policyVersion(),Kind.valueOf(row.kind()),
                state,state==State.COMPLETED,state==State.PENDING?"WAITING_VISIBLE":rejection);
    }

    static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch(JsonProcessingException invalid) { throw unavailable(); }
    }
    static String sha(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void affected(int count) { if(count!=1) throw unavailable(); }
}
