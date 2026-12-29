package com.recsys.ad.trade;

import com.recsys.ad.AdMixer;
import com.recsys.ad.persistence.mapper.addb.DeliveryPilotMapper;
import com.recsys.ad.persistence.model.DeliveryPilotRows.*;
import com.recsys.ad.trade.TrialAssignmentService.Arm;
import com.recsys.ad.trade.TrialAssignmentService.Candidate;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.CampaignBook.Charge;
import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;

import java.util.*;

import static com.recsys.ad.trade.PilotStore.*;

/** 受控单槽签发。纯候选、同号准备、独立分配、原子预占各自具有明确故障边界。 */
public final class PilotDeliveryService implements Owner {
    private static final int RATIO=5000;
    private static final int DURATION=1000;
    private final PilotSettlement payments;
    private final PilotStore store;
    private final DeliveryPilotMapper sql;
    private final AdMixer mixer;
    private final PilotAuction auction;
    private final TrialAssignmentService trials;

    /** 不装配试验服务时不能接收试验流量。 */
    public PilotDeliveryService(PilotSettlement payments,AdMixer mixer,PilotAuction auction,TrialAssignmentService trials) {
        this.payments=payments;
        store=payments.store;
        sql=payments.sql;
        this.mixer=mixer;
        this.auction=auction;
        this.trials=trials;
    }

    private record Offer(long owner,long adId,long itemId,String title,int position,long amount,String basisSha,
                         CampaignProjection.Terms terms,String model,Integer score) {}
    private record Proposal(List<Slot> organic,List<Slot> mixed,Offer offer,long contextExpires) {}

    /** 重试先比对主体与意图。仅持久准备的唯一胜者可以分配试验和获得预占。 */
    @Override public Delivery issue(PersonalIdentity actor,UUID id,Request request,Context context) {
        identity(actor,id);
        input(request!=null && key(request.placement()) && "FEED".equals(request.scene()) && request.contextRef()!=null
                && request.size()>=2 && request.size()<=50);
        var intent=digest(List.of("pilot-issue-v1",actor,id,request));
        var previous=sql.operation(store.scope,id.toString(),false);
        if(previous!=null) {
            same(actor,previous);
            match(previous.intent().equals(intent));
            if(!previous.state().equals("PREPARED")) return view(previous);
        }
        var member=member(actor);
        var policy=policy(actor,request.placement());
        require(policy.issuing() && policy.receiving());
        input(context!=null && !context.items().isEmpty() && context.items().size()<=50
                && context.items().stream().distinct().count()==context.items().size()
                && context.items().stream().allMatch(i->i>0) && context.expiresMs()>payments.clock.getAsLong());
        boolean experiment=policy.trial()!=null;
        require(!experiment || trials!=null && sql.gaps(store.scope,policy.trial())==0);
        var op=previous;
        if(op==null) {
            var quotes=auction.candidates(member.userId(),policy.keyword(),Charge.valueOf(policy.charge()),
                    policy.floorMicros(),experiment);
            var proposal=prepare(actor,request,context,member,policy,quotes);
            long now=payments.clock.getAsLong();
            byte[] bytes=serialize(proposal);
            sql.start(new Operation(store.scope,id.toString(),actor.source(),actor.subject(),actor.device(),request.placement(),
                    request.contextRef().toString(),intent,bytes,CatalogEventCodec.digest(bytes),policy.trial(),
                    proposal.offer()==null?"ORGANIC":"PREPARED",proposal.offer()==null?"NO_SLOT":"SELECTED",now,
                    Math.min(Math.addExact(now,30000L),context.expiresMs())));
            op=sql.operation(store.scope,id.toString(),false);
            same(actor,op);
            match(op.intent().equals(intent));
        }
        if(!"PREPARED".equals(op.state())) return view(op);
        Proposal prepared=proposal(op);
        if(!prepared.organic().stream().allMatch(s->context.items().contains(Long.valueOf(s.itemId()))))
            return fallback(op,"CONTEXT_CHANGED");
        Candidate candidate=null;
        if(experiment) {
            var offer=prepared.offer();
            if(offer.score()==null || !hash(offer.model())) return fallback(op,"UNKNOWN");
            candidate=new Candidate(policy.trial(),actor.source(),offer.owner(),actor.subject(),id,offer.adId(),
                    op.digest(),offer.model(),offer.score());
            try {
                var assignment=trials.enter(candidate);
                if(assignment.arm()!=Arm.TREATMENT) return fallback(op,assignment.arm().name());
            } catch(PublicErrorException refused) {
                // 模型或来源与批准试验不符时留下可清点的缺口，停止给该试验新增机会。
                return fallback(op,"UNKNOWN");
            }
        }
        return reserve(actor,id,prepared,candidate);
    }

    private Proposal prepare(PersonalIdentity actor,Request r,Context context,Member m,Placement p,
                             List<PilotAuction.Quote> quotes) {
        var natural=context.items().stream().map(item->new RecommendItem(item,0,List.of(),"")).toList();
        var organic=slots(mixer.mix(natural,List.of(),r.size()),null);
        for(var quote:quotes.stream().limit(10).toList()) {
            var ad=quote.ad();
            if(ad==null || ad.creativeId()!=0 || !p.charge().equals(ad.bidType()) || ad.adId()<=0 || ad.itemId()<=0
                    || ad.advertiserId()<=0 || ad.title()==null || ad.title().length()>300 || !hash(quote.basisSha())
                    || p.trialOwner()!=null && p.trialOwner()!=ad.advertiserId()) continue;
            long amount=quote.amount().movePointRight(6).longValueExact();
            if(amount<p.floorMicros()) continue;
            long now=payments.clock.getAsLong();
            if(!capacity(actor,p,ad.advertiserId(),ad.adId(),now)) continue;
            var terms=payments.books.eligible(ad.advertiserId(),ad.adId(),ad.itemId(),Charge.valueOf(ad.bidType()),m.audienceId(),now);
            if(terms==null) continue;
            var mixed=slots(mixer.mix(natural,List.of(ad),r.size()),ad.title());
            var slot=mixed.stream().filter(Slot::sponsored).findFirst().orElse(null);
            if(slot==null || mixed.size()<2) continue;
            var offer=new Offer(ad.advertiserId(),ad.adId(),ad.itemId(),ad.title(),slot.position(),amount,
                    quote.basisSha(),terms,quote.modelSha(),quote.upliftPpm());
            return new Proposal(organic,mixed,offer,context.expiresMs());
        }
        return new Proposal(organic,organic,null,context.expiresMs());
    }

    private static List<Slot> slots(List<com.recsys.common.ad.FeedEntry> list,String title) {
        return list.stream().map(e->new Slot(e.position(),Long.toString(e.itemId()),e.ad(),e.ad()?title:null)).toList();
    }

    private boolean capacity(PersonalIdentity actor,Placement p,long owner,long ad,long now) {
        var count=sql.frequency(store.scope,actor.subject(),owner,ad,FinanceLedger.day(now));
        return count.ads()<p.perAd() && count.total()<p.perOwner();
    }

    private Delivery reserve(PersonalIdentity actor,UUID id,Proposal prepared,Candidate candidate) {
        return store.tx.execute(tx->{
            var op=sql.operation(store.scope,id.toString(),true);
            same(actor,op);
            if(!"PREPARED".equals(op.state())) return view(op);
            var m=member(actor);
            var p=policy(actor,op.placement());
            var offer=prepared.offer();
            var a=payments.ledger.lock(offer.owner());
            long now=payments.clock.getAsLong();
            if(!p.issuing() || !p.receiving() || now>=op.deadlineMs() || prepared.contextExpires()-now<=DURATION)
                return organic(op,"STOPPED");
            if(!capacity(actor,p,offer.owner(),offer.adId(),now)) return organic(op,"FREQUENCY");
            var current=payments.books.eligible(offer.owner(),offer.adId(),offer.itemId(),
                    Charge.valueOf(p.charge()),m.audienceId(),now);
            if(current==null || !offer.terms().equals(current)) return organic(op,"STALE");
            if(candidate!=null) {
                if(sql.gaps(store.scope,p.trial())!=0) return organic(op,"STOPPED");
                try {trials.forReservation(candidate);}
                catch(PublicErrorException unavailable) {return organic(op,"UNKNOWN");}
            }
            int day=FinanceLedger.day(now);
            if(!payments.books.reserve(a,current,day,offer.amount())) return organic(op,"LIMIT");
            String ref=UUID.randomUUID().toString();
            payments.ledger.reserve(a,ref,offer.amount(),now);
            var q=new Qualification(store.scope,ref,op.opId(),op.source(),op.subject(),a.advertiserId(),
                    offer.adId(),current.campaign(),current.group(),current.version(),offer.position(),p.charge(),
                    offer.amount(),day,now,Math.min(now+300000,prepared.contextExpires()),null,"HELD",null,null);
            changed(sql.create(q));
            changed(sql.finish(op,"ISSUED","SPONSORED"));
            payments.event(q,"RESERVE",now);
            return view(sql.operation(store.scope,op.opId(),false));
        });
    }

    private Delivery fallback(Operation initial,String reason) {
        return store.tx.execute(tx->{
            var op=sql.operation(store.scope,initial.opId(),true);
            return "PREPARED".equals(op.state())?organic(op,reason):view(op);
        });
    }

    private Delivery organic(Operation op,String reason) {
        changed(sql.finish(op,"ORGANIC",reason));
        return view(sql.operation(store.scope,op.opId(),false));
    }

    /** 原资格只在原主体和原设备上可读，过期或释放后的查询不再返回可展示广告。 */
    @Override public Delivery operation(PersonalIdentity actor,UUID id) {
        identity(actor,id);
        var op=sql.operation(store.scope,id.toString(),false);
        same(actor,op);
        return view(op);
    }

    private Delivery view(Operation op) {
        var id=UUID.fromString(op.opId());
        var context=UUID.fromString(op.contextId());
        if(!"ISSUED".equals(op.state()))
            return new Delivery(id,context,Status.valueOf(op.state()),"PREPARED".equals(op.state())?List.of():proposal(op).organic(),
                    null,null,null,false,null,null);
        var q=sql.issued(store.scope,op.opId());
        match(q!=null);
        boolean eligible=payments.clock.getAsLong()<q.expiresMs() && !q.state().equals("RELEASED");
        return new Delivery(id,context,Status.valueOf(q.state()),eligible?proposal(op).mixed():List.of(),
                UUID.fromString(q.ref()),q.issuedMs(),q.expiresMs(),q.visibleMs()!=null,RATIO,DURATION);
    }

    private static byte[] serialize(Proposal proposal) {
        try {return JSON.writeValueAsBytes(proposal);}
        catch(java.io.IOException invalid) {throw new PublicErrorException(ErrorCode.BAD_REQUEST);}
    }

    private static Proposal proposal(Operation op) {
        match(CatalogEventCodec.digest(op.proposal()).equals(op.digest()));
        try {return JSON.readValue(op.proposal(),Proposal.class);}
        catch(java.io.IOException invalid) {throw new PublicErrorException(ErrorCode.CONFLICT);}
    }

    /** 可见先于收费，同资格不同号不重复消耗。非法计时明确拒绝，同号重试不能替换证据。 */
    @Override public Receipt receive(PersonalIdentity actor,UUID id,ReceiptRequest body) {
        identity(actor,id);
        input(body!=null && body.qualificationRef()!=null && body.kind()!=null && body.position()>0 && body.position()<=50
                && body.ratioBps()>=0 && body.ratioBps()<=10000 && body.continuousMs()>=0 && body.continuousMs()<=300000);
        if(body.kind()!=Kind.VISIBLE) input(body.ratioBps()==0 && body.continuousMs()==0 && !body.hidden());
        String intent=digest(List.of("pilot-receipt-v1",actor,id,body));
        return store.tx.execute(tx->{
            var q=sql.get(store.scope,body.qualificationRef().toString(),true);
            require(q!=null);
            var op=sql.operation(store.scope,q.opId(),false);
            same(actor,op);
            var prior=sql.receipt(store.scope,id.toString());
            if(prior!=null) {
                match(prior.intent().equals(intent));
                return response(prior,q);
            }
            require(body.position()==q.positionNo());
            var p=policy(actor,op.placement());
            if(body.kind()!=Kind.RELEASE) require(p.receiving());
            long now=payments.clock.getAsLong();
            if("HELD".equals(q.state()) && now>=q.expiresMs()) q=payments.finish(q,false,"EXPIRED",now);
            boolean accepted="HELD".equals(q.state()) && now>=q.issuedMs() && switch(body.kind()) {
                case VISIBLE -> q.visibleMs()==null && body.ratioBps()>=RATIO && !body.hidden()
                        && body.continuousMs()>=DURATION && now-q.issuedMs()>=body.continuousMs();
                case CLICK -> q.visibleMs()!=null && q.charge().equals("CPC");
                case RELEASE -> q.visibleMs()==null;
            };
            var proof=new Proof(store.scope,id.toString(),q.ref(),intent,body.kind().name(),accepted,now);
            changed(sql.accept(proof));
            if(accepted) {
                if(body.kind()==Kind.VISIBLE) {
                    changed(sql.visible(q,now));
                    q=sql.get(q.scope(),q.ref(),false);
                    payments.event(q,"VISIBLE",now);
                }
                if(body.kind()==Kind.RELEASE) q=payments.finish(q,false,intent,now);
                else if(body.kind()==Kind.CLICK || q.charge().equals("CPM")) q=payments.finish(q,true,intent,now);
            }
            return response(proof,q);
        });
    }

    /** 按原号核对原受理结论及最新终态。 */
    @Override public Receipt receipt(PersonalIdentity actor,UUID id) {
        identity(actor,id);
        var proof=sql.receipt(store.scope,id.toString());
        if(proof==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        var q=sql.get(store.scope,proof.ref(),false);
        same(actor,sql.operation(store.scope,q.opId(),false));
        return response(proof,q);
    }

    private static Receipt response(Proof r,Qualification q) {
        return new Receipt(UUID.fromString(r.commandId()),UUID.fromString(r.ref()),Kind.valueOf(r.kind()),r.accepted(),
                Status.valueOf(q.state()),q.settlement(),r.acceptedMs());
    }

    private void identity(PersonalIdentity actor,UUID id) {
        input(id!=null);
        require(actor!=null && store.scope.equals(actor.scope()));
    }

    private Member member(PersonalIdentity actor) {
        Member m=sql.member(store.scope,actor.source(),actor.subject());
        require(m!=null && m.active());
        return m;
    }

    private Placement policy(PersonalIdentity actor,String placement) {
        var p=sql.policy(store.scope,actor.source(),placement);
        require(p!=null);
        return p;
    }

    private void same(PersonalIdentity actor,Operation op) {
        if(op==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        require(actor.source().equals(op.source()) && actor.subject().equals(op.subject()) && actor.device().equals(op.device()));
        member(actor);
    }
}
