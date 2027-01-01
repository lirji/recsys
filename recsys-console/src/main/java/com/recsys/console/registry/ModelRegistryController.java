package com.recsys.console.registry;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.console.persistence.mapper.primary.ModelRegistryMapper;
import com.recsys.console.persistence.mapper.primary.ModelRegistryMapper.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** 隔离版本目录。只核对受信执行方已产生的证据，不能由浏览器发起部署或登记制品。 */
@RestController
@RequestMapping("/api/console")
@ConditionalOnProperty(name="recsys.console.registry.enabled",havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
public class ModelRegistryController {
    private static final String ID = "[a-zA-Z0-9_-]{1,48}";
    private static final String SHA = "[a-f0-9]{64}";
    private static final List<String> MODEL = List.of("REGISTERED","VALIDATED","APPROVED","SHADOW","CANARY","ACTIVE");
    private static final List<String> FEATURE = List.of("REGISTERED","BACKFILLED","COMPARED","APPROVED","ACTIVE");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private final ModelRegistryMapper mapper;
    private final ResourceAccess access;
    private final TransactionTemplate tx;
    private final boolean writes;

    public ModelRegistryController(ModelRegistryMapper mapper,ResourceAccess access,PlatformTransactionManager manager,
                                   @Value("${recsys.console.registry.commands:false}") boolean writes) {
        this.mapper=mapper;
        this.access=access;
        this.tx=new TransactionTemplate(manager);
        this.tx.setTimeout(10);
        this.writes=writes;
    }

    record Manifest(String owner,List<String> consumers,List<String> members,FeatureSchema schema,
                    String featureId,String featureVersion,String featureDigest,Map<String,String> artifacts) {}
    record Probe(String member,String loaded,boolean inference,boolean latency,boolean capacity,boolean traffic) {}
    record Proof(String digest,long revision,String action,String approvalRef,String previous,
                 boolean compatible,boolean guardrails,long samples,long mismatches,List<Probe> probes) {}
    record Command(String resourceId,String targetVersion,long expectedVersion,String action,
                   String scopeRef,String approvalRef,String policyRef) {}
    record Result(UUID commandId,Command command,String state,long revision) {}
    record Row(String resource,String version,String strategy,String target,String state,long revision,String digest) {}
    record Page(List<Row> rows,String cursor) {}
    record Detail(Row row,Manifest manifest,Proof evidence,String policyRef,boolean fresh,List<String> allowedActions) {}

    private static void check(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.CONFLICT);
    }

    private static void input(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
    }

    private static boolean id(String value) { return value!=null && value.matches(ID); }

    private static <T> T parse(String raw,Class<T> type) {
        try { return JSON.readValue(raw,type); }
        catch (IOException | IllegalArgumentException bad) { throw new PublicHttpException(ErrorCode.CONFLICT); }
    }

    private static Row row(Entry e) {
        return new Row(e.resource(),e.version(),e.strategy(),e.target(),e.state(),e.revision(),e.digest());
    }

    private Key authorize(String kind,String resource,String version) {
        input(id(resource) && id(version));
        access.require("registry",kind,"view");
        return new Key(access.scope(),kind,resource,version);
    }

    private Entry read(Key key) {
        var e=mapper.read(key);
        if (e==null) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return e;
    }

    /** 授权单位为当前部署下的整类目录。分页前已限定范围和目录。 */
    @GetMapping("/{kind:models|features}")
    public Page list(@PathVariable String kind,@RequestParam(defaultValue="") String cursor,
                     @RequestParam(required=false) String state,@RequestParam(required=false) String version,
                     @RequestParam(required=false) String artifact) {
        access.require("registry",kind,"view");
        input((cursor.isEmpty() || cursor.matches(ID+"/"+ID)) && (state==null || id(state)) && (version==null || id(version)));
        // 只允许按本类制品定位版本；不使用时间邻近或其他制品摘要推断依赖。
        input(artifact==null || artifact.matches(SHA));
        var entries=mapper.list(access.scope(),kind,cursor,state,version,artifact);
        var rows=entries.stream().limit(25).map(ModelRegistryController::row).toList();
        return new Page(rows,entries.size()>25 ? rows.getLast().resource()+"/"+rows.getLast().version() : null);
    }

    private static Manifest manifest(String kind,Entry e) {
        var m=parse(e.manifest(),Manifest.class);
        check(m!=null && id(m.owner()) && m.schema()!=null && validIds(m.members()) && validIds(m.consumers())
                && m.artifacts()!=null && m.artifacts().values().stream().allMatch(v -> v!=null && v.matches(SHA)));
        if (kind.equals("models")) {
            check(m.artifacts().keySet().equals(Set.of("sample","code","parameters","model","vocabulary","evaluation"))
                    && id(m.featureId()) && id(m.featureVersion()) && m.featureDigest()!=null && m.featureDigest().matches(SHA));
        } else {
            check(m.artifacts().keySet().equals(Set.of("generation","calculation"))
                    && "".equals(m.featureId()) && "".equals(m.featureVersion()) && "".equals(m.featureDigest()));
        }
        return m;
    }

    private static boolean validIds(List<String> ids) {
        return ids!=null && !ids.isEmpty() && ids.size()<=128 && ids.stream().allMatch(ModelRegistryController::id)
                && new HashSet<>(ids).size()==ids.size();
    }

    private static String next(String kind,String state) {
        if (state.equals("STANDBY")) return "ROLLBACK";
        var stages=kind.equals("models")?MODEL:FEATURE;
        int index=stages.indexOf(state);
        return index<0 || index+1==stages.size()?null:stages.get(index+1);
    }

    private static String permission(String action) {
        return switch(action) {
            case "APPROVED" -> "approve";
            case "ROLLBACK" -> "rollback";
            case "VALIDATED","COMPARED" -> "validate";
            case "RETIRED" -> "retire";
            default -> "promote";
        };
    }

    /** 仅返回结构化字段及允许的下一步。执行时在锁内再次判权和核验证据。 */
    @GetMapping("/{kind:models|features}/{id}/versions/{version}")
    public Detail detail(@PathVariable String kind,@PathVariable String id,@PathVariable String version) {
        var e=read(authorize(kind,id,version));
        var m=manifest(kind,e);
        if (kind.equals("models")) access.require("registry","features","view");
        var proof=e.proof()==null?null:parse(e.proof(),Proof.class);
        if (proof!=null) {
            check(id(proof.action()) && id(proof.approvalRef()) && proof.digest()!=null && proof.digest().matches(SHA)
                    && proof.previous()!=null && (proof.previous().isEmpty() || proof.previous().matches(SHA))
                    && proof.probes()!=null && proof.probes().size()<=128 && proof.probes().stream()
                    .allMatch(p -> p!=null && id(p.member()) && p.loaded()!=null && p.loaded().matches(SHA)));
        }
        var actions=new ArrayList<String>();
        if (writes && e.fresh() && proof!=null && proof.revision()==e.revision() && e.digest().equals(proof.digest())
                && permitted(kind,e,proof.action(),access.actor()) && access.allows("registry",kind,permission(proof.action())))
            actions.add(proof.action());
        return new Detail(row(e),m,proof,e.policyRef(),e.fresh(),actions);
    }

    private static boolean permitted(String kind,Entry e,String action,String actor) {
        if (action==null) return false;
        if (action.equals("RETIRED")) return !Set.of("ACTIVE","RETIRED").contains(e.state());
        return action.equals(next(kind,e.state())) && (!action.equals("APPROVED")
                || (!e.validator().isBlank() && !actor.equals(e.validator())));
    }

    private static void verifyProof(Entry e,Manifest m,Proof p,String action,long revision) {
        check(e.fresh() && p!=null && e.digest().equals(p.digest()) && action.equals(p.action())
                && revision==p.revision() && p.compatible() && p.guardrails() && p.samples()>0 && p.mismatches()==0
                && id(p.approvalRef()) && (e.approval().isEmpty() || p.approvalRef().equals(e.approval())));
        check(p.probes()!=null && p.probes().size()==m.members().size());
        var remaining=new HashSet<>(m.members());
        for (var probe:p.probes()) {
            check(probe!=null && remaining.remove(probe.member()) && e.digest().equals(probe.loaded())
                    && probe.inference() && probe.latency() && probe.capacity()
                    && (!List.of("ACTIVE","ROLLBACK","CANARY").contains(action) || probe.traffic()));
        }
    }

    private void featureDependency(Key key,Entry e,Manifest m) {
        var f=read(authorize("features",m.featureId(),m.featureVersion()));
        var schema=manifest("features",f);
        check(f.fresh() && f.state().equals("ACTIVE") && m.featureDigest().equals(f.digest()) && m.schema().equals(schema.schema())
                && f.target().equals(e.target()) && f.strategy().equals(e.strategy())
                && schema.consumers().contains(key.resource()));
        var proof=parse(f.proof(),Proof.class);
        check(proof!=null && ("ACTIVE".equals(proof.action()) || "ROLLBACK".equals(proof.action())));
        verifyProof(f,schema,proof,proof.action(),f.revision()-1);
    }

    private Result result(Receipt r,String kind) {
        if (r==null || !kind.equals(r.kind()) || !access.actor().equals(r.actor()))
            throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return new Result(r.commandId(),parse(r.payload(),Command.class),r.state(),r.revision());
    }

    /** 关闭命令后仍允许原主体在当前目录权限下核对已提交的结果。 */
    @GetMapping("/{type:model|feature}-commands/{commandId}")
    public Result receipt(@PathVariable String type,@PathVariable UUID commandId) {
        access.require("registry",type+"s","view");
        return result(mapper.receipt(access.scope(),commandId),type+"s");
    }

    /** 严格限定请求大小和字段，不接受浏览器传入的清单、成员或探针结果。 */
    @PutMapping(value="/{type:model|feature}-commands/{commandId}",consumes="application/json")
    public Result submit(@PathVariable String type,@PathVariable UUID commandId,HttpServletRequest request) throws IOException {
        if (!writes) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        var bytes=request.getInputStream().readNBytes(2049);
        input(bytes.length<=2048 && request.getParameterMap().isEmpty());
        Command c;
        try { c=JSON.readValue(bytes,Command.class); }
        catch (IOException bad) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
        input(c!=null && id(c.action()) && id(c.approvalRef()) && c.expectedVersion()>=0
                && c.policyRef()!=null && c.policyRef().matches(SHA));
        var key=authorize(type+"s",c.resourceId(),c.targetVersion());
        String payload=JSON.writeValueAsString(c);
        return tx.execute(status -> apply(key,commandId,c,payload));
    }

    private Result apply(Key key,UUID command,Command c,String payload) {
        // 特征与模型存在跨目录依赖，使用范围级事务锁，避免回切与模型晋级交错。
        check(mapper.lockScope(key.scope()));
        String kind=key.kind(),actor=access.actor(),action=c.action();
        access.require("registry",kind,permission(action));
        var old=mapper.receipt(key.scope(),command);
        if (old!=null) {
            var replay=result(old,kind);
            check(payload.equals(old.payload()));
            return replay;
        }
        var e=read(key);
        check((e.strategy()+"/"+e.target()).equals(c.scopeRef()) && e.revision()==c.expectedVersion()
                && permitted(kind,e,action,actor) && c.policyRef().equals(e.policyRef()));
        var m=manifest(kind,e);
        var proof=parse(e.proof(),Proof.class);
        verifyProof(e,m,proof,action,e.revision());
        check(c.approvalRef().equals(proof.approvalRef()));
        if (kind.equals("models") && !action.equals("RETIRED")) featureDependency(key,e,m);
        var lane=mapper.lane(key,e.strategy(),e.target());
        var active=lane.stream().filter(x -> x.state().equals("ACTIVE")).findFirst().orElse(null);
        String prior=active==null?"":active.digest();
        check(prior.equals(proof.previous()));
        String next=action.equals("ROLLBACK")?"ACTIVE":action;
        if (Set.of("BACKFILLED","COMPARED","SHADOW","CANARY","ACTIVE").contains(next)) {
            check(lane.stream().allMatch(x -> x.state().equals("ACTIVE")
                    || (x.resource().equals(key.resource()) && x.version().equals(key.version()))));
        }
        if (action.equals("ROLLBACK")) check(active!=null && active.previous().equals(e.digest())
                && mapper.uniqueDigest(key,e.strategy(),e.target(),e.digest()));
        if (kind.equals("features") && action.equals("RETIRED"))
            check(!mapper.referenced(key));
        if (next.equals("ACTIVE") && active!=null) {
            // 保留前一套不可变输入。回滚同样需新证据和新回执，禁止原地改包。
            var oldKey=new Key(key.scope(),kind,active.resource(),active.version());
            check(mapper.change(oldKey,active.revision(),"STANDBY",actor,active.previous(),active.approval(),null)==1);
        }
        String approval=action.equals("APPROVED")?c.approvalRef():e.approval();
        check(mapper.change(key,e.revision(),next,actor,prior,approval,c.policyRef())==1);
        var receipt=new Receipt(command,actor,kind,payload,next,e.revision()+1);
        check(mapper.record(key.scope(),receipt)==1);
        return result(receipt,kind);
    }
}
