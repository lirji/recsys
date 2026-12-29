package com.recsys.behavior.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.behavior.persistence.mapper.primary.SessionSignalMapper;
import com.recsys.behavior.persistence.mapper.primary.SessionSignalMapper.*;
import com.recsys.behavior.persistence.mapper.primary.VerifiedReceiptMapper;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalSession.*;
import com.recsys.common.personal.PersonalStreams;
import com.recsys.platform.web.PublicHttpException;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

import static com.recsys.behavior.personal.VerifiedReceiptService.json;
import static com.recsys.common.personal.PersonalSession.*;
import static com.recsys.platform.web.PersonalRequests.*;

/** 受权会话单写服务。外部授权调用在事务外，同一设备的开关、事件、收据与投递义务在同一事务。 */
@Service
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.personal.sessions-enabled"},havingValue="true")
public final class SessionEventService {
    public record Event(UUID sessionRef,int seq,UUID deliveryId,long itemId,Kind kind,long occurredAt,
                        int durationMs,boolean visible,boolean focused) {
        public Event {
            input(sessionRef!=null && seq>0 && deliveryId!=null && itemId>0 && kind!=null && occurredAt>0
                    && durationMs>=0 && durationMs<=60_000 && (kind==Kind.CLICK)==(durationMs==0));
        }
        @Override public String toString() { return "SessionEvent[kind="+kind+",seq="+seq+"]"; }
    }

    public record Reply(String commandId,String sessionRef,String action,String state,String policyVersion,
                        long expiresAt,String generation,Integer seq) {}

    private static final ObjectMapper JSON=new ObjectMapper();
    private final SessionVerifier verifier;
    private final SessionSignalMapper sql;
    private final VerifiedReceiptMapper events;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final String scope;
    private final String traffic;
    private final boolean ingest;

    public SessionEventService(SessionVerifier verifier,@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,
            StringRedisTemplate redis,@Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.personal.session-ingest:false}") boolean ingest,
            @Value("${recsys.personal.verified:false}") boolean verified) {
        this.verifier=verifier;
        this.scope=scope;
        this.ingest=ingest;
        this.traffic=PersonalStreams.traffic(verified);
        this.redis=redis;
        this.sql=sessions.getMapper(SessionSignalMapper.class);
        this.events=sessions.getMapper(VerifiedReceiptMapper.class);
        tx=new TransactionTemplate(new DataSourceTransactionManager(
                sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource()));
        tx.setTimeout(5);
    }

    /** 开启须有独立授权。停止采集或撤权后仍允许本人关闭，不强迫重开授权才能删除。 */
    public Reply control(PersonalIdentity p,UUID id,Action action,UUID session) {
        bound(p);
        input(id!=null && action!=null && (action==Action.OPEN)==(session==null));
        String intent=PersonalIdentity.reference("session",action.name(),Objects.toString(session));
        var grant=action==Action.OPEN?authorize(Target.access(p)):null;
        return tx.execute(t->{
            sql.serialize(p);
            var old=sql.command(p,id.toString());
            if(old!=null) return replay(p,old,intent,false);
            var h=sql.current(p);
            long now=events.now();
            if(action==Action.OPEN) {
                if(!ingest) throw denied();
                if(h!=null) close(h,id,now);
                h=new Head(UUID.randomUUID().toString(),scope,traffic,p.subject(),p.source(),p.device(),grant.userId(),
                        VERSION,1,now,now+IDLE_MS,now+MAX_MS,false);
                affected(sql.open(h));
            } else {
                h=required(p,session.toString(),true);
                if(!h.closed()) h=close(h,id,now);
            }
            return commit(p,id,h,action.name(),intent,null,h.generation(),now);
        });
    }

    /** 请求重复不刷新兴趣或闲置期限，序号相同但内容改变则拒绝。 */
    public Reply submit(PersonalIdentity p,UUID id,Event event) {
        bound(p);
        input(id!=null && event!=null);
        var grant=authorize(new Target(p,event.sessionRef,event.deliveryId,event.itemId));
        String intent=VerifiedReceiptService.sha(json(event));
        return tx.execute(t->{
            sql.serialize(p);
            var old=sql.command(p,id.toString());
            if(old!=null) return replay(p,old,intent,true);
            if(!ingest || !event.visible || !event.focused) throw denied();
            var h=required(p,event.sessionRef.toString(),true);
            long now=events.now();
            if(h.userId()!=grant.userId()) throw denied();
            if(!active(h,now)) throw conflict();
            var existing=sql.existing(h.ref(),event.seq);
            if(existing!=null) {
                if(!intent.equals(existing.intent())) throw conflict();
                return commit(p,id,h,"EVENT",intent,event.seq,existing.generation(),now);
            }
            if(h.generation()>CAP || now>=grant.expiresMs() || event.occurredAt>now
                    || now-event.occurredAt>LATE_MS || event.occurredAt-event.durationMs<Math.max(h.opened(),grant.issuedMs())) throw conflict();
            var signal=new Signal(h.ref(),event.seq,intent,h.generation()+1,event.itemId,grant.exposureId().toString(),
                    grant.categoryKey(),event.kind.name(),event.occurredAt,event.durationMs,now);
            // 播放进度只接收增量，停留不允许时间段重叠，点击只用已经核对的可见点击。
            if(!sql.eligible(p,signal,traffic) || sql.overlaps(signal)) throw conflict();
            affected(sql.insert(signal));
            var next=advance(h,Math.min(h.hard(),now+IDLE_MS),false);
            publish(next,id,now,sql.recent(h.ref()));
            return commit(p,id,next,"EVENT",intent,event.seq,next.generation(),now);
        });
    }

    /** 只允许本人同一设备读，当前授权撤销时清理活动会话。 */
    public Reply find(PersonalIdentity p,UUID id,boolean event) {
        bound(p);
        var cmd=sql.command(p,id.toString());
        if(cmd==null || event!="EVENT".equals(cmd.action())) throw missing();
        if(!"CLOSE".equals(cmd.action())) authorize(Target.access(p));
        return replay(p,cmd,null,event);
    }

    /** 推荐服务已独立查过用户授权。过期或已关闭返回冲突，投影落后时只返回无增益的合法上下文。 */
    public Context context(Owner owner) {
        bound(owner.person());
        if(!ingest) throw denied();
        var h=required(owner.person(),owner.sessionRef().toString(),false);
        if(!active(h,events.now())) throw conflict();
        var expected=snapshot(h,List.of());
        try {
            Object value=redis.opsForHash().get(key(scope,traffic,owner.sessionRef()),"snapshot");
            if(value instanceof String data && data.length()<32768) {
                var state=JSON.readValue(data,Snapshot.class);
                if(state.generation()==h.generation() && state.expiresAt()==h.idle() && state.openedAt()==h.opened()
                        && state.traffic().equals(traffic) && state.active() && state.sessionRef().equals(owner.sessionRef())) {
                    return new Context(owner,h.userId(),state,true);
                }
            }
        } catch(Exception notFresh) {
            // 可选增益丢失不能替代授权，且不能从旧缓存恢复不同代次。
        }
        return new Context(owner,h.userId(),expected,false);
    }

    /** 每轮清理数量有上限。关闭信号先提交，已发布的会话快照和回执按独立保留期清除。 */
    public int expire() {
        return Objects.requireNonNull(tx.execute(t->{
            long now=events.now();
            var due=sql.expired(scope,traffic,now);
            for(var h:due) close(h,UUID.randomUUID(),now);
            sql.purge(scope,traffic,now);
            sql.purgeEvents(scope,traffic);
            return due.size();
        }));
    }

    private Permit authorize(Target target) {
        try {
            var grant=verifier.permit(target);
            if(grant==null || !grant.target().equals(target) || !traffic.equals(grant.traffic())) throw denied();
            return grant;
        } catch(PublicHttpException failure) {
            if(failure.getStatusCode().value()==403) {
                tx.executeWithoutResult(t->{
                    sql.serialize(target.person());
                    var h=sql.current(target.person());
                    if(h!=null) close(h,UUID.randomUUID(),events.now());
                });
            }
            throw failure;
        }
    }

    private Head required(PersonalIdentity p,String ref,boolean lock) {
        var h=sql.head(p,ref,lock);
        if(h==null || !traffic.equals(h.traffic()) || !VERSION.equals(h.policy())) throw missing();
        return h;
    }

    private Reply replay(PersonalIdentity p,Original old,String intent,boolean event) {
        if((intent!=null && !intent.equals(old.intent())) || event!="EVENT".equals(old.action())) throw conflict();
        return reply(old,required(p,old.ref(),false),events.now());
    }

    private Reply commit(PersonalIdentity p,UUID id,Head h,String action,String intent,Integer seq,long generation,long now) {
        var original=new Original(id.toString(),h.ref(),action,intent,seq,generation);
        if(sql.save(new Saved(p,original,now))!=1) throw conflict();
        return reply(original,h,now);
    }

    private Reply reply(Original cmd,Head h,long now) {
        return new Reply(cmd.commandId(),cmd.ref(),cmd.action(),active(h,now)?"OPEN":h.closed()?"CLOSED":"EXPIRED",
                h.policy(),h.idle(),Long.toString(cmd.generation()),cmd.seq());
    }

    private Head advance(Head h,long idle,boolean closed) {
        affected(sql.update(new Current(h.ref(),h.generation()+1,idle,closed)));
        return new Head(h.ref(),scope,traffic,h.subject(),h.source(),h.device(),h.userId(),h.policy(),
                h.generation()+1,h.opened(),idle,h.hard(),closed);
    }

    private Head close(Head h,UUID cause,long now) {
        var next=advance(h,Math.min(now,h.idle()),true);
        sql.erase(h.ref());
        publish(next,cause,now,List.of());
        return next;
    }

    private Snapshot snapshot(Head h,List<Point> recent) {
        return new Snapshot(h.policy(),traffic,uuid(h.ref()),h.generation(),h.opened(),h.idle(),h.hard(),!h.closed(),recent);
    }

    private void publish(Head h,UUID cause,long now,List<Point> recent) {
        String id=UUID.randomUUID().toString();
        String body=json(Map.of("schemaVersion",1,"eventId",id,"scope",scope,"sourceId",h.source(),
                "aggregateType","SESSION","aggregateId",h.ref(),"version",h.generation(),"occurredAt",now,
                "causationId",cause,"payload",snapshot(h,recent)));
        affected(events.emit(new VerifiedReceiptMapper.Event(id,scope,traffic,h.ref(),"SESSION",body)));
    }

    private void bound(PersonalIdentity p) {
        if(!scope.equals(p.scope()) || PersonalIdentity.NO_DEVICE.equals(p.device())) throw denied();
    }
    private static boolean active(Head h,long now) { return !h.closed() && now>=h.opened() && now<h.idle(); }
    private static void affected(int rows) { if(rows!=1) throw unavailable(); }
}
