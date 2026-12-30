package com.recsys.recengine.personal;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recall.LocalPaletteEncoder;
import com.recsys.recall.SyntheticPosterIndex;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

import static com.recsys.platform.web.PersonalRequests.*;

/** 隔离图片试验。仅接受服务端签准的合成样板。保留短时向量，内容字节在本次调用结束前清零。 */
@Service
@ConditionalOnProperty(name={"recsys.personal.images.enabled","recsys.personal.search.enabled"},havingValue="true")
public final class ImageQueryService implements AutoCloseable {
    private static final int MAX_COMMANDS=512;
    private static final int MAX_COMMANDS_PER_SUBJECT=32;
    private static final int MAX_ACTIVE=32;
    private static final int MAX_PER_OWNER=2;
    private static final long TOMBSTONE=600_000L;
    private final SyntheticPosterIndex index;
    private final PersonalSearchService search;
    private final LongSupplier clock;
    private final long ttl;
    private final Semaphore readers=new Semaphore(2);
    private final ScheduledExecutorService sweeper=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("personal-image-cleanup").daemon().factory());
    private final Object gate=new Object();
    private final Map<Key,Entry> entries=new HashMap<>();
    private volatile boolean stopped;
    private SharedImageCommands shared;

    private record Key(PersonalIdentity owner,UUID command) {}
    enum State { PENDING, READY, DELETED, EXPIRED }
    public record View(String state,String imageRef,long expiresAt) {}
    private static final class Entry {
        final UUID ref=UUID.randomUUID();
        final long expiresAt;
        String hash;
        State state=State.PENDING;
        float[] vector;
        Entry(long expiresAt,String hash) { this.expiresAt=expiresAt;this.hash=hash; }
        boolean live() { return state==State.READY || state==State.PENDING; }
        void clear(State terminal) {
            if(vector!=null) Arrays.fill(vector,0);
            vector=null;
            hash=null;
            state=terminal;
        }
        View view() { return new View(state.name(),state==State.READY?ref.toString():null,expiresAt); }
    }

    /** 只有隔离开关和版本许可均成立时才创建入口。该试验不跨实例保存或传递内容。 */
    public ImageQueryService(PersonalSearchService search,
                             @Value("${recsys.integration.scope}") String scope,
                             @Value("${recsys.personal.search.dataset}") String dataset,
                             @Value("${recsys.personal.images.manifest:}") String file,
                             @Value("${recsys.personal.images.sha256:}") String pin,
                             @Value("${recsys.personal.images.ttl-seconds:90}") int seconds) throws Exception {
        this(search,loadIndex(file,pin,scope,dataset),seconds,System::currentTimeMillis);
    }

    /** 共享模式显式绑定主源。开关启用但组件缺失时拒绝退回单机。 */
    @Autowired
    public ImageQueryService(PersonalSearchService search,
                             @Value("${recsys.integration.scope}") String scope,
                             @Value("${recsys.personal.search.dataset:}") String dataset,
                             @Value("${recsys.personal.images.manifest:}") String file,
                             @Value("${recsys.personal.images.sha256:}") String pin,
                             @Value("${recsys.personal.images.ttl-seconds:90}") int seconds,
                             @Value("${recsys.personal.images.shared:false}") boolean enabled,
                             org.springframework.beans.factory.ObjectProvider<SharedImageCommands> store) throws Exception {
        this(search,scope,dataset,file,pin,seconds);
        if(enabled) shared=store.getObject();
    }

    private static SyntheticPosterIndex loadIndex(String file,String pin,String scope,String dataset) {
        try { return SyntheticPosterIndex.load(Path.of(file),pin,scope,dataset,System.currentTimeMillis()); }
        catch(Exception invalid) {
            org.slf4j.LoggerFactory.getLogger(ImageQueryService.class).warn("合成图片索引未获准，保留文字入口");
            return null;
        }
    }

    ImageQueryService(PersonalSearchService search,SyntheticPosterIndex index,int seconds,LongSupplier clock) {
        if(seconds<5 || seconds>120) throw new IllegalArgumentException("临时图片有效期不合法");
        this.search=Objects.requireNonNull(search);
        this.index=index;
        this.clock=clock;
        ttl=seconds*1000L;
    }

    ImageQueryService(PersonalSearchService search,SyntheticPosterIndex index,int seconds,SharedImageCommands shared) {
        this(search,index,seconds,System::currentTimeMillis);
        this.shared=Objects.requireNonNull(shared);
    }

    @PostConstruct void start() {
        if(index==null && shared==null) return;
        sweeper.scheduleWithFixedDelay(this::sweep,1,2,TimeUnit.SECONDS);
    }

    /** 未经准入的会话无法读到样板，也无法发起推理。 */
    public List<SyntheticPosterIndex.Example> examples(PersonalIdentity person) {
        authorize(person);
        return index.examples();
    }

    /** 先限制并发读取与输入大小。相同命令同文重读，异文冲突，已删除的命令不能复活。 */
    public View put(PersonalIdentity person,UUID command,String media,long length,InputStream body) {
        authorize(person);
        search.acquire(person,"image",3);
        if(!"image/png".equals(media) && !"image/jpeg".equals(media))
            throw new PublicHttpException(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
        if(length>LocalPaletteEncoder.MAX_BYTES) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
        if(!readers.tryAcquire()) throw busy();
        byte[] bytes=null;
        try {
            bytes=body.readNBytes(LocalPaletteEncoder.MAX_BYTES+1);
            if(bytes.length>LocalPaletteEncoder.MAX_BYTES) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            input(length<0 || bytes.length==length);
            String hash=index.checkedDigest(media,bytes);
            if(shared!=null) {
                authorize(person);
                var view=shared.store(person,command,index.version(),hash,ttl,index.expiresAt());
                authorize(person);
                return view;
            }
            return accept(new Key(person,command),hash,bytes,media);
        } catch(IOException|IllegalArgumentException invalid) {
            throw badRequest();
        } finally {
            if(bytes!=null) Arrays.fill(bytes,(byte)0);
            readers.release();
        }
    }

    private View accept(Key key,String hash,byte[] bytes,String media) {
        Entry entry;
        synchronized(gate) {
            long now=clock.getAsLong();
            expire(now);
            if(stopped || now>=index.expiresAt()) throw denied();
            var existing=entries.get(key);
            if(existing!=null) {
                if(existing.live() && !hash.equals(existing.hash)) throw conflict();
                return existing.view();
            }
            if(commandLimit(key) || entries.values().stream().filter(Entry::live).count()>=MAX_ACTIVE
                    || entries.entrySet().stream().filter(e->e.getValue().live()
                    && e.getKey().owner.subject().equals(key.owner.subject())).count()>=MAX_PER_OWNER) throw busy();
            entry=new Entry(Math.min(now+ttl,index.expiresAt()),hash);
            entries.put(key,entry);
        }
        float[] pending=null;
        try {
            // 解码和用户授权检查不得持有登记锁。删除、撤权及到期可在解码期间同时生效。
            pending=index.encode(media,bytes);
            authorize(key.owner);
            synchronized(gate) {
                expire(clock.getAsLong());
                if(stopped || entry.state!=State.PENDING || entries.get(key)!=entry) throw conflict();
                entry.vector=pending;
                entry.state=State.READY;
                pending=null;
                return entry.view();
            }
        } finally {
            if(pending!=null) Arrays.fill(pending,0);
            synchronized(gate) { if(entry.state==State.PENDING) entry.clear(State.DELETED); }
        }
    }

    /** 每次回查都会复核授权。终态没有可继续搜索的引用。 */
    public View read(PersonalIdentity person,UUID command) {
        authorize(person);
        if(shared!=null) return shared.read(person,command,index.version());
        synchronized(gate) {
            expire(clock.getAsLong());
            var entry=entries.get(new Key(person,command));
            if(entry==null) throw missing();
            return entry.view();
        }
    }

    /** 删除只需要原主体，不依赖继续获批上传。先到的删除也登记墓碑，覆盖网络中还未到达的提交。 */
    public View remove(PersonalIdentity person,UUID command) {
        if(shared!=null) return shared.store(person,command,null,null,0,0);
        synchronized(gate) {
            long now=clock.getAsLong();
            expire(now);
            var key=new Key(person,command);
            Entry entry=entries.get(key);
            if(entry==null) {
                if(commandLimit(key) || stopped) throw busy();
                entry=new Entry(now,null);
                entries.put(key,entry);
            }
            entry.clear(State.DELETED);
            return entry.view();
        }
    }

    /** 检索线程只取得不可逆的候选次序，签发前重新核验同一临时对象。 */
    SearchPipeline.Visual resolve(PersonalIdentity owner,UUID reference) {
        authorize(owner);
        if(shared!=null) {
            shared.resolve(owner,reference,index.version());
            return new SearchPipeline.Visual(index.version(),()->{
                authorize(owner);
                String hash=shared.resolve(owner,reference,index.version());
                return index.nearestExample(hash,100);
            },()->{
                authorize(owner);
                shared.resolve(owner,reference,index.version());
            });
        }
        Entry entry;
        synchronized(gate) {
            expire(clock.getAsLong());
            entry=entries.entrySet().stream().filter(e->e.getKey().owner.equals(owner))
                    .map(Map.Entry::getValue).filter(e->e.state==State.READY && e.ref.equals(reference))
                    .findFirst().orElseThrow(()->missing());
        }
        return new SearchPipeline.Visual(index.version(),()->{
            synchronized(gate) {
                requireCurrent(entry);
                return index.nearest(entry.vector,100);
            }
        },()->{
            authorize(owner);
            synchronized(gate) { requireCurrent(entry); }
        });
    }

    private void requireCurrent(Entry entry) {
        expire(clock.getAsLong());
        if(stopped || entry.state!=State.READY || clock.getAsLong()>=entry.expiresAt) throw missing();
    }

    private void authorize(PersonalIdentity p) {
        try {
            if(stopped || index==null || clock.getAsLong()>=index.expiresAt()) throw denied();
            search.imagesAllowed(p);
        } catch(RuntimeException denied) {
            if(shared!=null && !stopped && index!=null) shared.revoke(p);
            synchronized(gate) {
                entries.forEach((k,entry)->{
                    if(p.equals(k.owner) && entry.live()) entry.clear(State.DELETED);
                });
            }
            throw denied;
        }
    }

    /** 独立回收，不依赖页面存活、再次访问或模型可用性。 */
    void sweep() {
        if(shared!=null) {
            try {
                var active=shared.sweep();
                if(index!=null) for(var p:active) {
                    try { authorize(p); } catch(PublicHttpException revoked) { /* 已清除该主体引用。 */ }
                }
            } catch(RuntimeException unavailable) {
                // 短时断库不能使调度线程永久退出；查询本身也按库时拒绝过期引用。
                org.slf4j.LoggerFactory.getLogger(ImageQueryService.class).warn("临时图案回收未完成，下一轮重试");
            }
            return;
        }
        List<PersonalIdentity> owners;
        synchronized(gate) {
            expire(clock.getAsLong());
            owners=entries.entrySet().stream().filter(e->e.getValue().live()).map(e->e.getKey().owner).distinct().toList();
        }
        for(var p:owners) {
            try { authorize(p); }
            catch(RuntimeException revoked) { /* authorize 已经撤销该主体的所有临时向量。 */ }
        }
    }
    /** 对乱序删除保留的墓碑也计入主体限额，已有条目始终允许删除。 */
    private boolean commandLimit(Key key) {
        return entries.size()>=MAX_COMMANDS || entries.keySet().stream()
                .filter(k->k.owner.subject().equals(key.owner.subject())).count()>=MAX_COMMANDS_PER_SUBJECT;
    }
    private void expire(long now) {
        entries.values().removeIf(e->{
            if(now>=e.expiresAt && e.live()) e.clear(State.EXPIRED);
            return !e.live() && now>=e.expiresAt+TOMBSTONE;
        });
    }
    int storedVectors() {
        synchronized(gate) { return (int)entries.values().stream().filter(e->e.vector!=null).count(); }
    }
    private static PublicHttpException busy() { return new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS); }

    /** 服务关闭时同步抹除尚未到期的内存，等待中的提交无法重新发布。 */
    @PreDestroy @Override public void close() {
        stopped=true;
        sweeper.shutdownNow();
        synchronized(gate) {
            entries.values().forEach(e->e.clear(State.DELETED));
            entries.clear();
        }
    }
}
