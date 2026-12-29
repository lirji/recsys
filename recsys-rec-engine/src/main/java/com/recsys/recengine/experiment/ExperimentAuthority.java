package com.recsys.recengine.experiment;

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
        write.executeWithoutResult(tx->{
            var first=append(data,null,null);
            affected(store.init(first));
        });
    }

    @PreDestroy public void close(){ heartbeat.shutdownNow(); }

    /** 同一启动批次仅允许单调前进，读库失败时不写心跳。 */
    synchronized void refresh() {
        var head=head(false);
        if(active==null || head.revision()>active.revision()) {
            active=new Loaded(head.version(),head.revision(),restore(head));
        }
        if(!active.version().equals(head.version()) || active.revision()!=head.revision())
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        store.observe(scope,instance,boot,active.version());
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
            return Map.of("version",h.version(),"snapshot",snapshot,"versions",store.history(scope),
                    "allowedActions",h.writable()?actions:List.of());
        });
        affected(store.audit(scope,access.actor(),history?"versions":"legacy","current"));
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
                var next=append(data,current,c);
                affected(store.advance(next));
                receipt=new Receipt(c.commandId(),"COMPLETED",next.version());
            }
            affected(store.finish(scope,actor,c.fingerprint(),c.action(),c.expected(),current.version(),receipt));
            return receipt;
        });
        if(result.state().equals("REJECTED")) throw new PublicHttpException(ErrorCode.CONFLICT);
        return result;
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
}
