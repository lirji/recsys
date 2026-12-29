package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.DeliveryPilotMapper;
import com.recsys.ad.persistence.mapper.addb.TrialMapper;
import com.recsys.ad.persistence.model.DeliveryPilotRows.*;
import com.recsys.common.ad.CatalogEventCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.LongSupplier;

import static com.recsys.ad.trade.PilotStore.*;

/** 资格行是全部终态的唯一仲裁者。过期、点击和转化均先锁原资格，再锁账户及原预算日。 */
public final class PilotSettlement {
    private static final Logger LOG=LoggerFactory.getLogger(PilotSettlement.class);
    final PilotStore store;
    final FinanceLedger ledger;
    final DeliveryPilotMapper sql;
    final CampaignProjection books;
    final LongSupplier clock;

    /** 使用同一投放库时钟，不采信浏览器的事件时刻。 */
    public PilotSettlement(PilotStore store,CampaignProjection books) {
        this(store,books,new FinanceLedger(store).sql::now);
    }

    PilotSettlement(PilotStore store,CampaignProjection books,LongSupplier clock) {
        this.store=store;
        this.books=books;
        this.clock=clock;
        ledger=new FinanceLedger(store);
        sql=store.sessions.getMapper(DeliveryPilotMapper.class);
    }

    /** 原号下只允许一次释放或入账。事务未提交时不得发布、确认或通知外部。 */
    Qualification finish(Qualification q,boolean charge,String evidence,long now) {
        match(q.state().equals("HELD") && (!charge || q.visibleMs()!=null && now<q.expiresMs()));
        var a=ledger.lock(q.advertiserId());
        books.settle(a,q.campaignId(),q.groupId(),q.dayId(),q.amount(),charge);
        ledger.settle(a,q.ref(),q.amount(),charge,digest(List.of("ad-v1",q,evidence)),now);
        changed(sql.close(q,charge?"CHARGED":"RELEASED",charge?"ad:"+q.ref():null,now));
        var settled=sql.get(q.scope(),q.ref(),false);
        event(settled,charge?"CHARGE":"RELEASE",now);
        return settled;
    }

    /** 与试验活动和账本同一事务，无论来源是否需要试验均有可重发的独立事实。 */
    void event(Qualification q,String kind,long now) {
        long amount="VISIBLE".equals(kind)?0:q.amount();
        var operation=sql.operation(q.scope(),q.opId(),false);
        if(operation.trial()!=null) {
            var trials=store.sessions.getMapper(TrialMapper.class);
            var opportunity=trials.find(q.scope(),q.opId());
            match(opportunity!=null && opportunity.treatment() && opportunity.trial().equals(operation.trial())
                    && opportunity.subject().equals(q.subject()) && opportunity.source().equals(q.source())
                    && opportunity.advertiserId()==q.advertiserId() && opportunity.adId()==q.adId());
            changed(trials.activity(opportunity,kind,amount,now));
        }
        String id=digest(List.of("pilot-v1",q.scope(),q.ref(),kind));
        var fact=new Fact(id,q.scope(),q.ref(),kind,q.advertiserId(),q.adId(),q.generation(),q.charge(),q.dayId(),amount,now);
        byte[] bytes;
        try {bytes=JSON.writeValueAsBytes(fact);}
        catch(java.io.IOException invalid) {throw new IllegalStateException("试点事实编码失败",invalid);}
        changed(sql.append(new Event(q.scope(),id,q.ref(),kind,bytes,CatalogEventCodec.digest(bytes),now,now,0,null)));
    }

    public record Fact(String eventId,String scope,String qualificationRef,String kind,long advertiserId,long adId,
                       long generation,String charge,int day,long amountMicros,long atMs) {}

    /** 有限扫描，按原号恢复。停止签发后仍须继续回收和原始事实重投。 */
    public int expire(int limit) {
        input(limit>0 && limit<=200);
        long now=clock.getAsLong();
        int n=sql.lapse(store.scope,now,limit);
        for(String ref:sql.expired(store.scope,now,limit)) {
            try {
                if(Boolean.TRUE.equals(store.tx.execute(tx->{
                    var q=sql.get(store.scope,ref,true);
                    if(q==null || !q.state().equals("HELD") || q.expiresMs()>now) return false;
                    finish(q,false,"EXPIRED",now);
                    return true;
                }))) n++;
            } catch(RuntimeException unavailable) {
                LOG.warn("pilot expiry pending type={}",unavailable.getClass().getSimpleName());
            }
        }
        return n;
    }

    public interface Sink {
        /** 返回表示独立接收端已经确认持久受理，必须按 eventId 去重。 */
        void send(String eventId,byte[] original);
    }

    /** 批量领取后离开数据库事务，响应丢失只会重投原字节，过期执行者不能补签确认。 */
    public int deliver(int limit,Sink sink) {
        input(limit>0 && limit<=100 && sink!=null);
        int count=0;
        var events=store.tx.execute(tx->sql.claim(store.scope,clock.getAsLong(),limit));
        for(var e:Objects.requireNonNull(events)) {
            try {
                match(CatalogEventCodec.digest(e.payload()).equals(e.digest()));
                sink.send(e.eventId(),e.payload().clone());
                count+=sql.sent(e,clock.getAsLong());
            } catch(RuntimeException unknown) {
                LOG.warn("pilot receipt pending type={}",unknown.getClass().getSimpleName());
            }
        }
        return count;
    }
}
