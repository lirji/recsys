package com.recsys.recengine.personal;

import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendRequest;
import com.recsys.common.exposure.NaturalQualification;
import com.recsys.common.personal.*;
import com.recsys.common.personal.Preferences.Snapshot;
import com.recsys.recengine.RecommendOrchestrator;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.experiment.ExperimentService;
import com.recsys.recengine.exposure.NaturalDelivery.Content;
import com.recsys.recengine.persistence.mapper.primary.PersonalDeliveryMapper.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 本人自然交付权威。新请求先登记版本，再执行计算，资格只在最终结果整批提交后成立。 */
@Service
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class VerifiedNaturalDeliveryService {
    private final PersonalDeliveryStore store;
    private final PreferenceAuthority users;
    private final ExperimentService experiments;
    private final RecommendOrchestrator ranking;
    private final ContentGateway content;
    private final boolean admission;
    private final boolean verified;
    private SessionInterestClient sessions;
    private boolean gain;
    private ObjectivePilot objectives;
    private PersonalSearchService search;
    private ImageQueryService images;

    /** 图片引用只由同一实例的获准临时对象服务解析。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void configureImages(ImageQueryService images) { this.images=images; }

    /** 本地检索独立开关，禁止用于正式测量来源。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void configureSearch(PersonalSearchService search) {
        if(verified) throw new IllegalArgumentException("检索试验不能启用正式测量");
        this.search=search;
    }

    /** 多目标仅接入隔离测量试验，生产来源不得复用。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void configureObjectives(ObjectivePilot objectives) {
        if(verified) throw new IllegalStateException("多目标试点仅支持隔离流量");
        this.objectives=objectives;
    }

    /** 独立启用会话采集与增益。关闭配置时不创建可选的行为域依赖。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void configureSessions(SessionInterestClient client,@Value("${recsys.personal.session-gain:false}") boolean gain) {
        this.sessions=client;
        this.gain=gain;
    }

    /** 只有经单独授权且存在可信设备标识的客户可申请会话。 */
    boolean sessionsAllowed(PersonalIdentity p,Snapshot prefs) {
        return sessions!=null && prefs.measure() && prefs.sessions() && !PersonalIdentity.NO_DEVICE.equals(p.device());
    }

    public VerifiedNaturalDeliveryService(PersonalDeliveryStore store,PreferenceAuthority users,ExperimentService experiments,
                                         RecommendOrchestrator ranking,ContentGateway content,
                                         @Value("${recsys.personal.admission:false}") boolean admission,@Value("${recsys.personal.verified:false}") boolean verified) {
        this.store=store;
        this.users=users;
        this.experiments=experiments;
        this.ranking=ranking;
        this.content=content;
        this.admission=admission;
        this.verified=verified;
    }

    /** 业务输入摘要不持久化原始搜索文本，禁止重放时替换关键词。 */
    public record Request(UUID id,String scene,int size,String query,UUID sessionRef,UUID imageRef) {
        public Request(UUID id,String scene,int size,String query,UUID sessionRef) { this(id,scene,size,query,sessionRef,null); }
        public Request(UUID id,String scene,int size,String query) { this(id,scene,size,query,null); }
        public Request {
            input(id!=null && size>=1 && size<=50 && ("FEED".equals(scene) || "SEARCH".equals(scene)));
            input("SEARCH".equals(scene)==(query!=null || imageRef!=null));
            if(query!=null) input(!query.isBlank() && query.length()<=128 && query.equals(query.strip())
                    && query.chars().noneMatch(Character::isISOControl));
        }
        String intent() {
            String base=PersonalIdentity.reference("delivery",scene,Integer.toString(size),Objects.toString(query));
            if(imageRef!=null) base=PersonalIdentity.reference("image-delivery",base,imageRef.toString());
            return sessionRef==null?base:PersonalIdentity.reference("session-delivery",base,sessionRef.toString());
        }
        @Override public String toString() { return "PersonalRequest["+id+"]"; }
    }

    private record Visible(Entry entry,Content content) {}
    private static Owner owner(PersonalIdentity p,Snapshot access) { return new Owner(p,access.userId()); }

    /** 并发输家只看原号，不生成第二次交付。停签后旧已完成命令仍可回查。 */
    public PersonalViews.View issue(PersonalIdentity p,Request request) {
        var prefs=users.read(p);
        var owner=owner(p,prefs);
        String id=request.id().toString();
        var op=store.sql.operation(owner,id);
        if(op!=null && !op.intent().equals(request.intent())) throw conflict();
        if(op!=null && "COMPLETE".equals(op.state())) return show(p,op,prefs);
        // 关闭本人搜索后仅允许已完成的历史回查。新原词不能穿透至通用问答或外部向量服务。
        if(!admission || "SEARCH".equals(request.scene()) && search==null) throw denied();
        if(request.imageRef()!=null && images==null) throw denied();
        var context=request.sessionRef()==null?null:session(p,prefs,request.sessionRef());
        if(op==null) {
            var policy=policy(p,null);
            if("SEARCH".equals(request.scene()) && !policy.allowSearch()) throw denied();
            String version=experiments.freeze(null).pinnedVersion();
            if(version==null || version.isBlank()) throw unavailable();
            op=store.start(new Start(owner,id,UUID.randomUUID().toString(),request.intent(),request.scene(),
                    request.size(),context==null?null:request.sessionRef().toString(),
                    context==null?PersonalIdentity.NO_DEVICE:p.device(),policy.version(),version));
        }
        var policy=policy(p,op.policyVersion());
        if("COMPLETE".equals(op.state()) || store.sql.claim(op.deliveryId(),op.fence())!=1) return read(p,request.id());
        long fence=op.fence()+1;
        try {
            compute(p,prefs,request,op,policy,fence,context);
        } catch(RuntimeException failure) {
            try { store.sql.release(op.deliveryId(),fence); }
            catch(RuntimeException release) { failure.addSuppressed(release); }
            throw failure;
        }
        return read(p,request.id());
    }

    private void compute(PersonalIdentity p,Snapshot prefs,Request request,Operation op,Policy policy,long fence,PersonalSession.Context context) {
        var req=new RecommendRequest(prefs.userId(),request.size(),request.scene().toLowerCase(Locale.ROOT),request.query());
        var interests=SessionInterestScorer.NONE;
        SessionUsage usage=null;
        if(context!=null) {
            var state=context.snapshot();
            if(gain && context.synchronizedView()) interests=SessionInterestScorer.from(state,store.sql.now());
            String mode=!gain?"OFF":!context.synchronizedView()?"MISSING":interests.boosts().isEmpty()?"EMPTY":"ACTIVE";
            usage=new SessionUsage(op.deliveryId(),state.policy(),state.generation(),mode);
        }
        ObjectivePilot.Target objective=null;
        if(objectives!=null && prefs.measure() && "FEED".equals(request.scene())
                && store.sql.allowsObjectives(op.deliveryId(),objectives.pin())) {
            var signals=usage!=null && "ACTIVE".equals(usage.outcome())?context.snapshot():null;
            objective=objectives.target(p,signals,store.sql.now());
        }
        var personal=new PersonalRanking(prefs,ids->store.permitted(p,ids),interests,objective);
        SearchPipeline.Decision decision=null;
        if("SEARCH".equals(request.scene()) && search!=null) {
            if(!policy.allowSearch()) throw denied();
            var visual=request.imageRef()==null?null:images.resolve(p,request.imageRef());
            decision=search.search(p,request.query(),request.size(),op.experimentVersion(),personal,visual);
        }
        var result=decision==null?ranking.personalCandidates(req,op.experimentVersion(),personal):decision.result();
        if(result==null || !op.experimentVersion().equals(result.version()) || result.response()==null
                || result.response().userId()!=prefs.userId() || !req.scene().equals(result.response().scene())
                || result.bucket()==null || result.bucket().length()>2000) throw unavailable();
        var rank=result.scoring();
        var chosen=new LinkedHashMap<Long,RecommendItem>();
        for(var item:result.response().items()) {
            if(item.itemId()<=0 || item.exposureId()!=null || chosen.putIfAbsent(item.itemId(),item)!=null) throw unavailable();
        }
        if(chosen.size()>op.size() || !chosen.isEmpty() && rank==null) throw unavailable();
        var latest=users.read(p);
        if(latest.userId()!=prefs.userId() || latest.revision()!=prefs.revision()) throw conflict();
        var ids=List.copyOf(chosen.keySet());
        var allowed=store.permitted(p,ids);
        var hydrated=ids.isEmpty()?Map.<Long,com.recsys.content.Item>of():content.requiredItems(ids);
        var entries=new ArrayList<Entry>();
        for(var item:chosen.values()) {
            if(!allowed.contains(item.itemId()) || latest.blocked(item.itemId())) continue;
            var actual=hydrated.get(item.itemId());
            if(actual==null || actual.itemId()!=item.itemId()) continue;
            Content display=new Content(actual.title(),actual.category(),actual.description());
            String reason=PublicReasonProjector.project(item.recallFrom());
            entries.add(new Entry(item.itemId(),entries.size()+1,UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                    display.category().isBlank()?null:display.category(),display.hash(),
                    reason==null?null:UUID.randomUUID().toString(),reason,PublicReasonProjector.VERSION));
        }
        long now=store.sql.now();
        var finalResult=new Result(op.deliveryId(),fence,result.bucket(),rank==null?"none":rank.requested(),
                rank==null?"none":rank.served(),rank==null?"empty":rank.reason(),rank==null?null:rank.artifact(),
                latest.revision(),now,Math.addExact(now,policy.ttlMs()),entries.size());
        // 计算期间若关闭、撤权或使用的活跃兴趣已变化，不允许将旧兴趣签发成新结果。
        if(context!=null) {
            var current=session(p,latest,request.sessionRef());
            if("ACTIVE".equals(usage.outcome()) && !context.equals(current)) throw conflict();
        }
        if(result.objectives()!=null && (objective==null || !objective.pin().equals(result.objectives().manifest())
                || !latest.measure())) throw conflict();
        if(!chosen.isEmpty() && objective!=null && result.objectives()==null) throw unavailable();
        if(decision!=null) search.confirm(p,decision);
        store.complete(p,finalResult,entries,usage,result.objectives(),decision);
    }

    private PersonalSession.Context session(PersonalIdentity p,Snapshot access,UUID ref) {
        if(!sessionsAllowed(p,access)) throw denied();
        var owner=new PersonalSession.Owner(p,ref);
        var view=sessions.read(owner);
        if(view==null || !owner.equals(view.owner()) || access.userId()!=view.userId()
                || !PersonalStreams.traffic(verified).equals(view.snapshot().traffic())) throw denied();
        if(!view.snapshot().active() || store.sql.now()>=view.snapshot().expiresAt()) throw conflict();
        return view;
    }

    /** 内部授权请求不反调行为端。事件须指向同设备、同会话的原交付和当前仍能看到的目标。 */
    public PersonalSession.Permit permit(PersonalSession.Target t) {
        var p=t.person();
        var prefs=users.read(p);
        if(!sessionsAllowed(p,prefs)) throw denied();
        if(t.itemId()==null) return new PersonalSession.Permit(t,prefs.userId(),policy(p,null).traffic(),null,null,null,null);
        var op=store.sql.delivery(owner(p,prefs),t.deliveryId().toString());
        if(op==null || !t.sessionRef().toString().equals(op.sessionRef()) || !p.device().equals(op.device())) throw missing();
        var policy=policy(p,op.policyVersion());
        var e=target(p,prefs,t.deliveryId(),t.itemId());
        return new PersonalSession.Permit(t,prefs.userId(),policy.traffic(),uuid(e.exposureId()),
                PersonalSession.category(e.category()),op.issuedMs(),op.expiresMs());
    }

    /** 原交付只做当前资格过滤，不补位、不改写原位置、不签发新引用。 */
    public PersonalViews.View read(PersonalIdentity p,UUID operation) {
        var prefs=users.read(p);
        var op=store.sql.operation(owner(p,prefs),operation.toString());
        if(op==null) throw missing();
        return show(p,op,prefs);
    }

    /** 独立广告操作只能引用本人、当前仍允许测量的自然信息流。搜索、过期或无内容上下文不能开新资格。 */
    public PersonalViews.View placementContext(PersonalIdentity p,UUID operation) {
        var prefs=users.read(p);
        var op=store.sql.operation(owner(p,prefs),operation.toString());
        if(op==null) throw missing();
        if(!"FEED".equals(op.scene()) || !prefs.measure()) throw denied();
        var view=show(p,op,prefs);
        if(!view.measurable() || view.items().isEmpty()) throw denied();
        return view;
    }

    private PersonalViews.View show(PersonalIdentity p,Operation op,Snapshot prefs) {
        var policy=policy(p,op.policyVersion());
        boolean done="COMPLETE".equals(op.state());
        String state=done?"COMPLETE":"READY".equals(op.state()) || op.expired()?"PAUSED":"PENDING";
        boolean measurable=done && prefs.measure() && store.sql.now()<op.expiresMs();
        List<PersonalViews.Item> items=done?visible(p,op,prefs).stream().map(v->new PersonalViews.Item(
                Long.toString(v.entry.itemId()),v.entry.position(),v.content.title(),v.entry.category(),v.content.description(),v.entry.exposureId(),
                measurable?v.entry.receiptRef():null,v.entry.reasonRef())).toList():List.of();
        store.audit(p,"READ",op.operationId());
        return new PersonalViews.View(op.operationId(),op.deliveryId(),state,op.policyVersion(),policy.ratio(),policy.durationMs(),
                op.issuedMs(),op.expiresMs(),measurable,done && !op.requested().equals(op.served()),
                done && items.isEmpty()?"NO_ELIGIBLE_ITEMS":null,items);
    }

    private List<Visible> visible(PersonalIdentity p,Operation op,Snapshot prefs) {
        var entries=store.sql.items(p.scope(),op.deliveryId());
        if(entries.size()!=op.slots()) throw unavailable();
        var ids=entries.stream().map(Entry::itemId).filter(id->!prefs.blocked(id)).toList();
        Set<Long> allowed=store.permitted(p,ids);
        if(allowed.isEmpty()) return List.of();
        var hydrated=content.requiredItems(ids.stream().filter(allowed::contains).toList());
        List<Visible> visible=new ArrayList<>();
        for(var entry:entries) {
            var actual=hydrated.get(entry.itemId());
            if(!allowed.contains(entry.itemId()) || actual==null || actual.itemId()!=entry.itemId()) continue;
            var snap=new Content(actual.title(),actual.category(),actual.description());
            if(entry.contentSha().equals(snap.hash())) visible.add(new Visible(entry,snap));
        }
        return visible;
    }

    private Policy policy(PersonalIdentity person,String version) {
        var policy=store.sql.policy(person,version);
        if(policy==null || policy.revoked() || !PersonalStreams.traffic(verified).equals(policy.traffic())) throw denied();
        tuple(policy);
        return policy;
    }

    private static NaturalQualification.Policy tuple(Policy policy) {
        var rule=new NaturalQualification.Policy(policy.version(),policy.ratio(),policy.durationMs(),policy.ttlMs());
        if(NaturalQualification.TEXT_POLICY_V1.version().equals(rule.version())
                && !rule.equals(NaturalQualification.TEXT_POLICY_V1)) throw unavailable();
        return rule;
    }

    /** 内部核对按原资格查固定策略，是否超时由行为端受理时的数据库时间裁决。 */
    public PersonalProof proof(PersonalProof.Request request) {
        var p=request.person();
        var prefs=users.read(p);
        var op=store.sql.proof(owner(p,prefs),request.exposureId().toString(),request.receiptRef().toString());
        if(op==null) throw missing();
        var policy=policy(p,op.policyVersion());
        var e=visible(p,op,prefs).stream().map(Visible::entry).filter(x->request.exposureId().toString().equals(x.exposureId())
                && request.receiptRef().toString().equals(x.receiptRef())).findFirst().orElseThrow(()->missing());
        store.audit(p,"VERIFY",e.exposureId());
        return new PersonalProof(p,uuid(op.operationId()),uuid(op.deliveryId()),request.exposureId(),request.receiptRef(),
                prefs.userId(),e.itemId(),e.position(),e.category(),op.scene(),op.bucket(),op.experimentVersion(),
                op.requested(),op.served(),op.reason(),op.artifact(),policy.traffic(),tuple(policy),op.issuedMs(),
                op.expiresMs(),prefs.measure(),op.sessionRef()==null?null:uuid(op.sessionRef()),prefs.sessions());
    }

    /** 个人操作仅能选择原交付中当前仍可见的物品。 */
    Entry target(PersonalIdentity person,Snapshot access,UUID id,long item) {
        var d=store.sql.delivery(owner(person,access),id.toString());
        if(d==null) throw missing();
        policy(person,d.policyVersion());
        if(store.sql.now()>=d.expiresMs()) throw conflict();
        var result=visible(person,d,access).stream().map(Visible::entry).filter(e->e.itemId()==item)
                .findFirst().orElseThrow(()->missing());
        store.audit(person,"TARGET",d.deliveryId());
        return result;
    }

    /** 按原交付和物品核验理由，只返回已备案的公开模板。 */
    public PersonalViews.Explanation reason(PersonalIdentity person,UUID id,long item) {
        var access=users.read(person);
        var entry=target(person,access,id,item);
        var text=PublicReasonProjector.display(entry.template(),entry.reasonCode());
        return new PersonalViews.Explanation(text==null?null:entry.reasonCode(),text,access.writable());
    }
}
