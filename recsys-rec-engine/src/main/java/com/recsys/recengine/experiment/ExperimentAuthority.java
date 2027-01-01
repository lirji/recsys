package com.recsys.recengine.experiment;

import com.recsys.platform.security.CommandWindow;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 单组织单配置集。管理端读主库，分桶只读进程内的不可变快照。 */
@Service
@ConditionalOnProperty(name="recsys.experiment.versions.enabled",havingValue="true")
public class ExperimentAuthority {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ExperimentAuthority.class);
    private final TransactionTemplate write,read;
    private final ExperimentVersionMapper store;
    private final ResourceAccess access;
    private final ExperimentProperties props;
    private final ObjectProvider<StringRedisTemplate> redis;
    private final String scope,instance,boot=UUID.randomUUID().toString();
    private final boolean bootstrap,commands;
    private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"experiment-proof");t.setDaemon(true);return t;
    });
    record Loaded(String version,long revision,VersionPayload payload) {}
    private volatile Loaded active;
    @Value("${recsys.experiment.versions.guards:false}")
    boolean guards;
    @Value("${recsys.rank.strategy:v1}")
    private String defaultRank="v1";
    private RankAdmission admission;
    private ServingWindow servingWindow;

    @Autowired(required=false)
    void useWindow(ServingWindow window) { this.servingWindow=window; }

    /** 旧版本库无需新表。开启单独准入时，先安装 V002 再启动全部成员。 */
    @Autowired(required=false)
    void useAdmission(RankAdmission admission) { this.admission=admission; }

    public ExperimentAuthority(ExperimentVersionMapper store,ResourceAccess access,ExperimentProperties props,
            ObjectProvider<StringRedisTemplate> redis,@Qualifier("dataSource")DataSource dataSource,
            @Value("${recsys.experiment.versions.instance}") String instance,
            @Value("${recsys.experiment.versions.bootstrap:false}") boolean bootstrap,
            @Value("${recsys.experiment.versions.commands:false}") boolean commands) {
        this.store=store;this.access=access;this.props=props;this.redis=redis;
        this.scope=access.scope(); this.instance=VersionPayload.id(instance);
        this.bootstrap=bootstrap;this.commands=commands;
        var manager=new DataSourceTransactionManager(dataSource);
        write=new TransactionTemplate(manager);write.setTimeout(5);
        read=new TransactionTemplate(manager);read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** 只有显式迁移允许从原始 Redis 覆盖导入，连不上时禁止用空基线顶替。 */
    @PostConstruct
    public void start() {
        if(bootstrap && store.current(scope)==null) {
            var raw=redis.getObject().opsForHash().entries(RedisKeys.EXP_OVERRIDE);
            var values=new TreeMap<String,String>();
            raw.forEach((key,value)->values.put((String)key,(String)value));
            initialize(new VersionPayload(props,values));
        }
        refresh();
        heartbeat.scheduleWithFixedDelay(()->{
            try { refresh(); }
            catch(RuntimeException e) { LOG.warn("实验版本刷新失败，保留原快照并暂停区间证明: {}",e.getClass().getSimpleName()); }
        },5,5,TimeUnit.SECONDS);
    }

    void initialize(VersionPayload data) {
        // 首次初始化没有上一批实例证明，只能从不依赖该模型的安全基线开始。
        if(data.distributes() || data.usesOnnx(defaultRank) || admission!=null && admission.required(data)) throw new PublicHttpException(ErrorCode.CONFLICT);
        write.executeWithoutResult(tx->{
            var first=append(data,null,null);
            affected(store.init(first));
        });
    }

    @PreDestroy public void close(){ heartbeat.shutdownNow(); }

    /** 同一启动批次仅允许单调前进，读库失败时不写心跳。 */
    synchronized void refresh() {
        var head=head(false);
        var observed=admission==null ? null : admission.inspect(scope);
        if(active==null || head.revision()>active.revision()) {
            var candidate=restore(head);
            if (admission==null && candidate.usesOnnx(defaultRank))
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            if(admission!=null && admission.required(candidate) && (observed.state()!=RankAdmission.State.READY
                    || !observed.proof().equals(store.rankProof(scope,head.version())))) {
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            }
            active=new Loaded(head.version(),head.revision(),candidate);
        }
        if(!active.version().equals(head.version()) || active.revision()!=head.revision())
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        store.observe(scope,instance,boot,active.version());
        if(observed!=null) {
            affected(store.recordProbe(scope,instance,boot,active.version(),observed.state().code,observed.proof()));
        }
    }

    Loaded loaded(){ return active; }

    /** 未完成的混排交付恢复原版本，禁止用新配置混入原广告出价。 */
    Loaded loadVersion(String version) {
        if (active.version().equals(version)) return active;
        var row=store.version(scope,VersionPayload.id(version));
        var data=restore(row);
        return new Loaded(row.version(),row.revision(),data);
    }

    private static VersionPayload restore(Entry row) {
        if(row==null) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return VersionPayload.restore(row.payload(),row.digest());
    }

    private Entry head(boolean lock) {
        if(lock) store.lockHead(scope);
        Entry row=store.current(scope);
        if(row==null) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        return row;
    }

    /** 配置读取同样要求当前主体有权查看该配置集。 */
    public Map<String,Object> current(boolean history) {
        access.require("experiment","current","view");
        var actions=new ArrayList<String>();
        if(history && commands) for(String action:List.of("APPLY","CLEAR","ROLLBACK"))
            if(access.allows("experiment","current",action.toLowerCase(Locale.ROOT))) actions.add(action);
        Map<String,Object> result=read.execute(tx->{
            var h=head(false);
            var snapshot=restore(h).snapshot;
            if(!history) return snapshot;
            var resultMap = new LinkedHashMap<String,Object>();
            resultMap.put("version",h.version());
            resultMap.put("snapshot",snapshot);
            resultMap.put("versions",store.history(scope));
            resultMap.put("allowedActions",h.writable()?actions:List.of());
            if (guards) {
                var proof=store.guard(scope,h.version(),false);
                if (proof!=null) resultMap.put("guard",VersionPayload.parse(proof));
            }
            return resultMap;
        });
        affected(store.audit(scope,access.actor(),history?"versions":"legacy","current"));
        return result;
    }

    /** 只读指定时点的部署成员证据。无清单或空分母返回未知，不能用单节点替代整个批次。 */
    public Map<String,Object> readiness(Long asOf) {
        access.require("experiment","current","view");
        if (admission==null) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        var result=read.execute(tx -> {
            long now=store.databaseTime();
            long at=asOf==null ? now : asOf;
            if(at<=0 || at>now) throw new PublicHttpException(ErrorCode.VALIDATION_FAILED);
            var members=store.members(scope,at);
            long expected=members.stream().filter(Member::expected).count();
            long ready=members.stream().filter(m->"READY".equals(m.reason())).count();
            Map<String,Object> body=new LinkedHashMap<>();
            body.put("host","rec-engine"); body.put("strategy","onnx"); body.put("asOf",at);
            body.put("expected",expected); body.put("ready",ready);
            body.put("coverage",expected==0?null:(double)ready/expected);
            body.put("complete",expected>0 && ready==expected && expected==members.size());
            body.put("members",members);
            // 历史查询不能附上当前进程的统计。成员计数包含额外实例，避免隐藏混版。
            if (asOf==null && servingWindow!=null) {
                var proof=admission.current();
                if (proof!=null) {
                    long matching=members.stream().filter(m -> m.expected() && "READY".equals(m.reason())
                            && proof.artifact().equals(m.artifact()) && proof.probe().equals(m.probe())).count();
                    body.put("execution",servingWindow.snapshot(scope,instance,proof.artifact(),members.size(),matching,at/1000));
                }
            }
            return body;
        });
        affected(store.audit(scope,access.actor(),"readiness","onnx"));
        return result;
    }

    /** 历史快照不依赖当前 Redis 或静态配置。 */
    public Map<String,Object> version(String id) {
        access.require("experiment","current","view");
        var snapshot=restore(store.version(scope,VersionPayload.id(id))).snapshot;
        affected(store.audit(scope,access.actor(),"version",id));
        return Map.of("version",id,"snapshot",snapshot);
    }

    /** 原号只能返回原主体的已提交结果。 */
    public Receipt receipt(String id) {
        access.require("experiment","current","view");
        String actor=access.actor();
        var saved=store.receipt(scope,id);
        if(saved==null || !saved.actor().equals(actor)) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        affected(store.audit(scope,actor,"receipt",id));
        return new Receipt(id,saved.state(),saved.version());
    }

    /** 所有变更在同一个头锁下串行，先查重再检查版本。冲突回执提交后才转换成 HTTP 409。 */
    public Receipt submit(byte[] bytes) {
        access.require("experiment","current","view");
        var c=VersionPayload.Intent.read(bytes);
        String actor=access.actor();
        access.require("experiment","current",c.action().toLowerCase(Locale.ROOT));
        Receipt result=write.execute(tx->{
            var current=head(true);
            var previous=store.receipt(scope,c.commandId());
            if(previous!=null) {
                if(!actor.equals(previous.actor())) throw new PublicHttpException(ErrorCode.NOT_FOUND);
                if(!previous.intent().equals(c.fingerprint())) throw new PublicHttpException(ErrorCode.CONFLICT);
                return new Receipt(c.commandId(),previous.state(),previous.version());
            }
            if(!commands || !current.writable()) throw new PublicHttpException(ErrorCode.FORBIDDEN);
            Receipt receipt;
            if(!current.version().equals(c.expected())) {
                receipt=new Receipt(c.commandId(),"REJECTED",current.version());
            } else {
                if(c.target()!=null && store.history(scope).stream().noneMatch(m->m.version().equals(c.target())))
                    throw new PublicHttpException(ErrorCode.NOT_FOUND);
                var data=c.target()==null?restore(current).change(c):restore(store.version(scope,c.target()));
                boolean gated=data.usesOnnx(defaultRank) || admission!=null && admission.required(data);
                // 风控证明和模型准入分别核验，缺服务时不能把要求降为可选。
                boolean blocked = data.unverifiedRank(defaultRank)
                        || data.distributes() && !approved(current.version(),data);
                var proof=gated && admission!=null ? admission.current() : null;
                // 版本头已锁定。按当前部署成员核对同一旧版本上的探针，回退还须与原冻结模型匹配。
                if(blocked || gated && (proof==null || !store.ready(scope,current.version(),proof)
                        || c.target()!=null && !proof.equals(store.rankProof(scope,c.target())))) {
                    receipt=new Receipt(c.commandId(),"REJECTED",current.version());
                } else {
                    var next=append(data,current,c);
                    if(gated) affected(store.bindRank(scope,next.version(),proof));
                    affected(store.advance(next));
                    receipt=new Receipt(c.commandId(),"COMPLETED",next.version());
                }
            }
            affected(store.finish(scope,actor,c.fingerprint(),c.action(),c.expected(),current.version(),receipt));
            return receipt;
        });
        if(result.state().equals("REJECTED")) throw new PublicHttpException(ErrorCode.CONFLICT);
        return result;
    }

    private boolean approved(String baseline, VersionPayload candidate) {
        if (!guards) return false;
        var raw=store.guard(scope,baseline,true);
        if (raw==null) return false;
        var proof=VersionPayload.parse(raw);
        return proof.path("passed").asBoolean() &&
                VersionPayload.digest(candidate.frozen()).equals(proof.path("target").textValue());
    }

    private Version append(VersionPayload data,Entry head,VersionPayload.Intent command) {
        String payload=data.frozen();
        var entry=new Version(scope,UUID.randomUUID().toString(),head==null?1:head.revision()+1,payload,
                VersionPayload.digest(payload),VersionPayload.encode(data.snapshot),head==null?null:head.version(),
                command==null?null:command.target(),command==null?null:command.commandId());
        affected(store.append(entry));
        return entry;
    }

    private static void affected(int count) {
        if(count!=1) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
    }

    /** 停写后仍按当前授权查本人记录，不读取请求载荷。 */
    public CommandWindow.Page recent(String cursorKey,String state,java.time.Instant from,java.time.Instant to,int limit,String cursor) {
        access.require("experiment","current","view");
        String actor=access.actor();
        var window=new CommandWindow(cursorKey,"experiment/"+scope,actor,state,from,to,limit,cursor);
        var page=window.page(store.recent(scope,actor,window),"experiment_command");
        affected(store.audit(scope,actor,"commands","current"));
        return page;
    }
}
