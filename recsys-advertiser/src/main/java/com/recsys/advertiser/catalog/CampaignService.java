package com.recsys.advertiser.catalog;

import com.recsys.advertiser.persistence.mapper.primary.*;
import com.recsys.advertiser.persistence.mapper.primary.CampaignMapper.*;
import com.recsys.advertiser.persistence.mapper.primary.CampaignMapper.Record;
import com.recsys.common.ad.pilot.CampaignBook;
import com.recsys.common.ad.pilot.CampaignBook.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.Function;

import static com.recsys.advertiser.catalog.CampaignRules.*;
import static com.recsys.advertiser.catalog.CatalogProtocol.sha256;

/** 目录作为唯一写方。每个广告主只有一个待确认全量版本，RPC 在本地提交之后执行。 */
public final class CampaignService {
    private static final Logger LOG=LoggerFactory.getLogger(CampaignService.class);
    private final CatalogProperties policy;
    private final String scope;
    private final CatalogLocalTransactions tx;
    private final CatalogBusinessMapper business;
    private final CatalogLocalMapper local;
    private final CampaignMapper mapper;
    private final CatalogJson json;
    private final Publisher publisher;

    /** 显式绑定两物理分片、可靠源、投放范围与第三版脚本。 */
    public CampaignService(String scope,CatalogProperties policy,CatalogLocalTransactions tx,
            CatalogLocalMapper local,CatalogBusinessMapper business,CampaignMapper mapper,
            CatalogTaskMapper tasks,CatalogJson json,Publisher publisher) {
        input(scope!=null && scope.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}") && policy.sourceId()!=null && policy.enabled());
        this.scope=scope;
        this.policy=policy;
        this.tx=tx;
        this.local=local;
        this.business=business;
        this.mapper=mapper;
        this.json=json;
        this.publisher=Objects.requireNonNull(publisher);
        for(int shard=0;shard<2;shard++) match(CatalogSchemaInstaller.checksum(3).equals(tasks.schemaChecksum(shard,3)));
    }

    private Key key(long owner) {
        input(owner>0);
        return new Key(scope,owner);
    }

    /** 受权操作者同号恢复不会重新解释价格、版本或当前配置。 */
    public Receipt submit(long owner,String actor,UUID id,Request request) {
        validate(request);
        input(id!=null && actor!=null && !actor.isBlank() && actor.length()<=512);
        var key=key(owner);
        String who=sha256(json.encode(actor));
        String intent=sha256(json.encode(List.of(scope,policy.sourceId(),owner,id,who,request)));
        int shard=(int)(owner%2);
        var receipt=tx.on(shard,()->{
            var control=local.lockControl(shard);
            permit(policy.sourceId().toString().equals(control.sourceId()) && CatalogProtocol.TOPOLOGY.equals(control.topologyVersion()));
            var guard=local.lockGuard(shard,owner);
            permit(guard!=null);
            var repeat=mapper.get(key,id.toString());
            if(repeat!=null) {
                permit(who.equals(repeat.actorSha()));
                match(intent.equals(repeat.intentSha()));
                return repeat;
            }
            permit(policy.admissionEnabled() && control.initializationReady() && "ACTIVE".equals(control.mode())
                    && control.stopReason()==null);
            match(guard.activeCommandId()==null);
            var latest=mapper.latest(key);
            match(latest==null || "EFFECTIVE".equals(latest.phase()));
            var root=business.root(owner);
            permit(root!=null && root.advertiserId()==owner);
            var plans=decode(mapper.plans(key),Campaign.class);
            var groups=decode(mapper.groups(key),Group.class);
            var ads=decode(mapper.ads(key),Binding.class);
            if(latest!=null) {
                // 已发布历史与关系行不一致时禁止用新命令覆盖缺口。
                var current=read(latest);
                match(current.campaigns().equals(plans) && current.groups().equals(groups) && current.bindings().equals(ads));
            } else match(plans.isEmpty() && groups.isEmpty() && ads.isEmpty());
            change(owner,request,plans,groups,ads);
            long version=latest==null?1:Math.addExact(latest.generation(),1);
            var book=new CampaignBook(scope,policy.sourceId(),owner,version,id,guard.advertiserVersion(),
                    BigDecimal.valueOf(root.dailyBudget()).stripTrailingZeros().toPlainString(),"active".equals(root.status()),
                    plans,groups,ads);
            book.verify();
            byte[] bytes=json.encode(book);
            var row=new Record(scope,owner,id.toString(),shard,who,intent,version,request.kind().name(),
                    request.resourceRef(),request.expectedVersion()+1,sha256(bytes),bytes,Phase.PENDING.name());
            match(mapper.record(row)==1);
            return row;
        });
        return publish(receipt);
    }

    private void change(long owner,Request req,List<Campaign> plans,List<Group> groups,List<Binding> ads) {
        long id=req.resourceRef(),expected=req.expectedVersion();
        Edit row;
        switch(req.kind()) {
            case CAMPAIGN -> {
                var c=CampaignRules.plan(req,find(plans,Campaign::id,id));
                row=edit(owner,req,0,0,c.state().name(),c);
                match((expected==0?mapper.addPlan(row):mapper.setPlan(row))==1);
                replace(plans,Campaign::id,c);
            }
            case GROUP -> {
                var parent=required(plans,Campaign::id,req.parentRef());
                var g=CampaignRules.group(req,find(groups,Group::id,id),parent);
                row=edit(owner,req,parent.id(),0,g.state().name(),g);
                match((expected==0?mapper.addGroup(row):mapper.setGroup(row))==1);
                replace(groups,Group::id,g);
            }
            case AD -> {
                var group=required(groups,Group::id,req.parentRef());
                match(group.revision()==req.expectedParentVersion() && group.state()!=State.ARCHIVED
                        && required(plans,Campaign::id,group.campaignId()).state()!=State.ARCHIVED);
                var ad=business.ad(owner,id);
                permit(ad!=null && ad.advertiserId()==owner);
                var aggregate=business.lockAggregate((int)(owner%2),id);
                match(aggregate!=null && aggregate.advertiserId()==owner && !aggregate.deleted()
                        && aggregate.reservedVersion()==aggregate.lastMaterializedVersion()
                        && aggregate.reservedVersion()==req.expectedAdVersion());
                var old=find(ads,Binding::adId,id);
                match((old==null?0:old.revision())==expected);
                var binding=new Binding(id,group.id(),ad.itemId(),aggregate.reservedVersion(),expected+1);
                row=edit(owner,req,group.id(),binding.adVersion(),null,binding);
                match((expected==0?mapper.addAd(row):mapper.setAd(row))==1);
                replace(ads,Binding::adId,binding);
            }
        }
    }

    private Edit edit(long owner,Request r,long parent,long adVersion,String state,Object spec) {
        return new Edit(scope,owner,r.resourceRef(),parent,adVersion,state,r.expectedVersion()+1,json.encode(spec),r.expectedVersion());
    }

    /** 后台只推进已经受理的原始快照，多个实例可按原号并发复查。 */
    public int drain(int limit) {
        input(limit>0 && limit<=32);
        int n=0;
        for(var item:mapper.pending(scope,limit)) {
            var r=mapper.get(key(item.advertiserId()),item.commandId());
            if(r!=null && publish(r).phase()==Phase.EFFECTIVE) n++;
        }
        return n;
    }

    private Receipt publish(Record r) {
        if(!"PENDING".equals(r.phase())) return receipt(r);
        CampaignBook b=read(r);
        try {
            var ack=publisher.publish(new PublisherMessage(scope,policy.sourceId(),b.advertiserId(),b.version(),
                    b.commandId(),r.snapshotSha(),r.snapshotBytes().clone()));
            match(ack!=null && ack.advertiserId()==b.advertiserId() && ack.version()==b.version()
                    && b.commandId().equals(ack.commandId()) && r.snapshotSha().equals(ack.digest()));
            mapper.confirm(r);
            return get(b.advertiserId(),b.commandId());
        } catch(RuntimeException unavailable) {
            LOG.warn("campaign publication pending owner={} generation={} type={}",b.advertiserId(),b.version(),
                    unavailable.getClass().getSimpleName());
            mapper.touch(r);
            return receipt(r);
        }
    }

    /** 原号查询不会产生发布或重新准入。 */
    public Receipt get(long owner,UUID command) {
        var record=mapper.get(key(owner),command.toString());
        if(record==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        return receipt(record);
    }

    private Receipt receipt(Record r) {
        return new Receipt(UUID.fromString(r.commandId()),r.advertiserId(),Kind.valueOf(r.objectKind()),r.objectId(),
                r.revision(),r.generation(),r.snapshotSha(),Phase.valueOf(r.phase()));
    }

    private CampaignBook read(Record r) {
        match(scope.equals(r.scopeCode()) && sha256(r.snapshotBytes()).equals(r.snapshotSha()));
        var b=json.decode(r.snapshotBytes(),CampaignBook.class);
        match(b.advertiserId()==r.advertiserId() && b.version()==r.generation() && b.scope().equals(scope)
                && b.sourceId().equals(policy.sourceId()) && b.commandId().toString().equals(r.commandId()));
        b.verify();
        return b;
    }

    /** 模拟只读已生效的指定版本。 */
    public CampaignBook effective(long owner,long version) {
        var latest=mapper.latest(key(owner));
        match(latest!=null && latest.phase().equals("EFFECTIVE") && latest.generation()==version);
        return read(latest);
    }

    /** 同一页从单个快照计算自身与继承约束，投放仍须在 adDb 重验预算和审批。 */
    public Page<?> page(long owner,Kind kind,Long parent,Long resource,State state,long cursor,int limit,boolean writable) {
        input(kind!=null && cursor>=0 && limit>0 && limit<=100 && (resource==null || resource>0)
                && (kind==Kind.CAMPAIGN?parent==null:parent!=null && parent>0)
                && (kind!=Kind.AD || state==null));
        var row=mapper.latest(key(owner));
        if(row==null) {
            if(parent!=null || resource!=null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
            return new Page<>(List.of(),null,0,Phase.EFFECTIVE);
        }
        var b=read(row);
        var phase=Phase.valueOf(row.phase());
        boolean mayEdit=writable && phase==Phase.EFFECTIVE && policy.admissionEnabled();
        var now=Instant.now().atZone(ZoneId.of("Asia/Shanghai"));
        if(kind==Kind.GROUP) required(b.campaigns(),Campaign::id,parent);
        if(kind==Kind.AD) required(b.groups(),Group::id,parent);
        var views=new ArrayList<View<Object>>();
        long last=0;
        Long next=null;
        List<?> items=switch(kind){case CAMPAIGN->b.campaigns();case GROUP->b.groups();case AD->b.bindings();};
        for(Object item:items) {
            var g=item instanceof Binding link?required(b.groups(),Group::id,link.groupId()):item instanceof Group x?x:null;
            if(parent!=null && (kind==Kind.GROUP?g.campaignId():g.id())!=parent) continue;
            var c=item instanceof Campaign x?x:required(b.campaigns(),Campaign::id,g.campaignId());
            long id=item instanceof Binding link?link.adId():g==null?c.id():g.id();
            var own=g==null?c.state():g.state();
            if(id<=cursor || resource!=null && resource!=id || state!=null && state!=own) continue;
            if(views.size()==limit) {next=last;break;}
            last=id;
            var holds=new ArrayList<String>();
            if(phase==Phase.PENDING) holds.add("PROPAGATING");
            if(!b.advertiserActive()) holds.add("ADVERTISER");
            if(c.state()!=State.ACTIVE) holds.add("CAMPAIGN_"+c.state());
            if(now.toInstant().toEpochMilli()<c.startMs() || now.toInstant().toEpochMilli()>=c.endMs()) holds.add("WINDOW");
            if(g!=null) {
                if(g.state()!=State.ACTIVE) holds.add("GROUP_"+g.state());
                if(now.getHour()<g.startHour() || now.getHour()>=g.endHour()) holds.add("SCHEDULE");
            }
            List<Action> actions=List.of();
            if(mayEdit && c.state()!=State.ARCHIVED && own!=State.ARCHIVED)
                actions=kind==Kind.AD?List.of(Action.BIND):allowed(own);
            views.add(new View<>(item,holds.isEmpty(),List.copyOf(holds),actions));
        }
        if(resource!=null && views.isEmpty()) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        return new Page<>(List.copyOf(views),next,b.version(),phase);
    }

    private <T> List<T> decode(List<Fact> facts,Class<T> type) {
        var out=new ArrayList<T>();
        for(var f:facts) {
            T value=json.decode(f.specBytes(),type);
            long id=value instanceof Binding b?b.adId():value instanceof Group g?g.id():((Campaign)value).id();
            long rev=value instanceof Binding b?b.revision():value instanceof Group g?g.revision():((Campaign)value).revision();
            match(f.objectId()==id && f.revision()==rev);
            out.add(value);
        }
        return out;
    }

    private static <T> void replace(List<T> list,Function<T,Long> id,T value) {
        list.removeIf(x->id.apply(x).equals(id.apply(value)));
        list.add(value);
        list.sort(Comparator.comparing(id));
    }
    private static <T> T find(List<T> list,Function<T,Long> key,long id) {
        return list.stream().filter(x->key.apply(x)==id).findFirst().orElse(null);
    }
    private static <T> T required(List<T> list,Function<T,Long> key,long id) {
        T obj=find(list,key,id);
        if(obj==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        return obj;
    }
}
