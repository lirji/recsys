package com.recsys.ad.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.ad.persistence.mapper.addb.CampaignProjectionMapper;
import com.recsys.ad.persistence.model.CampaignProjectionRows.*;
import com.recsys.ad.persistence.model.FinanceRows.*;
import com.recsys.common.ad.*;
import com.recsys.common.ad.pilot.CampaignBook;
import com.recsys.common.ad.pilot.CampaignBook.*;

import java.time.*;
import java.util.*;

import static com.recsys.ad.trade.PilotStore.*;

/** 每个目录源显式绑定。版本推进和预占先锁同一账户，旧版原号可查但绝不覆盖新版本。 */
public final class CampaignProjection implements Publisher {
    private static final ObjectMapper CATALOG_JSON=new ObjectMapper().findAndRegisterModules();
    private final PilotStore store;
    private final FinanceLedger ledger;
    private final CampaignProjectionMapper sql;
    private final UUID source;

    /** 来源和环境由本机配置指定，不能由发布请求选择。 */
    public CampaignProjection(PilotStore store,UUID source) {
        this.store=store;
        this.source=Objects.requireNonNull(source);
        ledger=new FinanceLedger(store);
        sql=store.sessions.getMapper(CampaignProjectionMapper.class);
    }

    /** 先校验原文和完整结构，再按同一代作幂等确认。 */
    @Override public Confirmation publish(PublisherMessage msg) {
        require(msg!=null && source.equals(msg.sourceId()) && store.scope.equals(msg.scope()));
        input(msg.snapshot()!=null && msg.snapshot().length>0 && msg.snapshot().length<=524288 && msg.commandId()!=null);
        byte[] copy=msg.snapshot().clone();
        var b=decode(copy,msg.digest(),msg.advertiserId(),msg.version());
        match(b.commandId().equals(msg.commandId()));
        return store.tx.execute(tx->{
            var k=ledger.lock(b.advertiserId()).key();
            var prior=sql.version(k,b.version());
            if(prior!=null) match(prior.digest().equals(msg.digest()) && Arrays.equals(prior.payload(),copy));
            else {
                var current=sql.latest(k);
                match(current==null?b.version()==1:source.toString().equals(current.sourceId()) && b.version()==current.generation()+1);
                changed(sql.save(new Book(k.scope(),k.advertiserId(),b.version(),source.toString(),b.commandId().toString(),
                        msg.digest(),copy,ledger.sql.now())));
            }
            return new Confirmation(b.advertiserId(),b.version(),b.commandId(),msg.digest());
        });
    }

    private CampaignBook decode(byte[] bytes,String hash,long owner,long version) {
        match(CatalogEventCodec.digest(bytes).equals(hash));
        try {
            var b=JSON.readValue(bytes,CampaignBook.class);
            require(b.scope().equals(store.scope) && source.equals(b.sourceId()) && owner==b.advertiserId() && b.version()==version);
            b.verify();
            return b;
        } catch(java.io.IOException bad) {throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.BAD_REQUEST);}
    }

    record Terms(long advertiser,long campaign,long group,long version,String digest,long adVersion,String adDigest,
                 long accountLimit,long campaignLimit,long groupLimit) {}

    /** 只对来源、审批、活动时段、人群、原始广告版本同时有效的绑定产生预算参数。 */
    Terms eligible(long owner,long adId,long itemId,Charge charge,Long audience,long now) {
        Book head=sql.latest(ledger.keyOf(owner));
        if(head==null) return null;
        var book=decode(head.payload(),head.digest(),owner,head.generation());
        int hour=Instant.ofEpochMilli(now).atZone(ZoneId.of("Asia/Shanghai")).getHour();
        var e=book.effective(adId,charge,audience,now,hour).orElse(null);
        if(e==null || e.binding().itemId()!=itemId) return null;
        var a=sql.ad(adId,source.toString());
        if(a==null || a.deleted() || a.aggregateVersion()!=e.binding().adVersion() || a.itemId()==null || a.itemId()!=itemId) return null;
        try {
            var event=CATALOG_JSON.readValue(a.payload(),VersionedAdCatalogEvent.class);
            var hash=CatalogEventCodec.verify(event,CatalogEventCodec.key(adId),a.payload());
            if(!hash.equals(a.digest()) || !event.servable() || event.advertiserId()!=owner || !source.equals(event.sourceId())
                    || event.advertiserVersion()!=book.advertiserVersion() || event.aggregateVersion()!=a.aggregateVersion()
                    || event.ad().itemId()!=itemId || event.ad().audienceId()!=null && !event.ad().audienceId().equals(audience)
                    || Set.of("OCPC","OCPM").contains(event.ad().optimizationType())) return null;
            return new Terms(owner,e.campaign().id(),e.group().id(),book.version(),head.digest(),a.aggregateVersion(),hash,
                    e.accountLimit(),e.campaignLimit(),e.groupLimit());
        } catch(java.io.IOException | IllegalArgumentException invalid) {return null;}
    }

    /** 先依次锁并检查所有层，额度不足不留下半笔预占。 */
    boolean reserve(Account a,Terms terms,int day,long amount) {
        match(terms.advertiser()==a.advertiserId() && amount>0);
        if(!a.delivering() || a.available()<amount) return false;
        long[] ids={a.advertiserId(),terms.campaign(),terms.group()};
        long[] limits={terms.accountLimit(),terms.campaignLimit(),terms.groupLimit()};
        var changes=new ArrayList<Bucket>();
        boolean[] create=new boolean[3];
        for(int i=0;i<3;i++) {
            var delta=new Bucket(a.scope(),ids[0],day,i,ids[i],amount,0,limits[i],terms.version());
            var existing=sql.lock(delta);
            if(amount>limits[i] || existing!=null && existing.held()+existing.charged()>limits[i]-amount) return false;
            changes.add(delta);
            create[i]=existing==null;
        }
        for(int i=0;i<3;i++) changed(create[i]?sql.add(changes.get(i)):sql.apply(changes.get(i)));
        return true;
    }

    /** 只按原预占日、原层级和原金额结清，暂停和跨日均不重读今日上限。 */
    void settle(Account a,long campaign,long group,int day,long amount,boolean charge) {
        long[] ids={a.advertiserId(),campaign,group};
        for(int i=0;i<3;i++) changed(sql.apply(new Bucket(a.scope(),ids[0],day,i,ids[i],-amount,charge?amount:0,0,0)));
    }
}
