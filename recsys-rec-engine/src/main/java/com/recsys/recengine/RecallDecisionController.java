package com.recsys.recengine;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.recall.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.*;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 只读对照两路固定代倒排，不依赖推荐编排、曝光、实验或预算服务。 */
@RestController
@ConditionalOnProperty(name={"recsys.debug.decisions.enabled","recsys.debug.decisions.recall","recsys.security.enabled"},
        havingValue="true")
@PreAuthorize("hasRole('ADMIN')")
public class RecallDecisionController {
    private final RecentPositiveItemsSource source;
    private final I2iRecaller i2i;
    private final SwingRecaller swing;
    private final StringRedisTemplate redis;
    private final ResourceAccess access;
    private final FeatureRelease release;
    private final long subject;
    private final int limit;
    private final ThreadPoolExecutor pool=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("diagnostic-recall-",0).factory());

    public RecallDecisionController(RecentPositiveItemsSource source,I2iRecaller i2i,SwingRecaller swing,
            StringRedisTemplate redis,ResourceAccess access,RecallProperties props,
            @Value("${recsys.debug.decisions.test-user}") long subject,
            @Value("${recsys.feature.release}") String version) {
        this.source=source;
        this.i2i=i2i;
        this.swing=swing;
        this.redis=redis;
        this.access=access;
        this.release=FeatureRelease.parse(version);
        this.subject=subject;
        this.limit=props.getQuota().getI2iSeed();
        if(subject<=0 || limit<=0 || limit>100) throw new IllegalArgumentException("隔离召回配置错误");
    }

    record Side(String status,List<String> items,Integer raw,Long micros) {
        Side(String status,List<String> items) {this(status,items,null,null);}
    }
    record Batch(UUID batch,UUID generation,int seeds,Side i2i,Side swing) {}

    /** 同一测试主体只读一次种子；客户端不能选择用户、场景、特征代或路由。 */
    @PostMapping(value="/api/debug/decisions",params="mode=recall")
    public Batch compare(HttpServletRequest request) throws IOException {
        DiagnosticRequest.read(request, "mode=recall");
        authorize();
        var manifest=redis.opsForValue().get(release.manifest());
        if(!FeatureRelease.validManifest(manifest) || manifest.startsWith("v2|"))
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        var seeds=List.copyOf(source.recentPositiveItems(subject,limit));
        var ctx=new RecallContext(subject,100,"diagnostic",List.of(RecallChannel.I2I,RecallChannel.SWING),
                Map.of(),List.of(),null,seeds);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        var left=submit(i2i,ctx);
        var right=submit(swing,ctx);
        Side a=await(left,end), b=await(right,end);
        if(!manifest.equals(redis.opsForValue().get(release.manifest())))
            throw new PublicHttpException(ErrorCode.CONFLICT);
        authorize();
        return new Batch(UUID.randomUUID(),release.generation(),seeds.size(),a,b);
    }

    private void authorize() {
        if(!release.scope().equals(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        access.require("observation","recall-decision/"+subject,"view");
    }

    private Future<Side> submit(ChannelRecaller channel,RecallContext ctx) {
        try {
            return pool.submit(()->{
                long started=System.nanoTime();
                var rows=channel.recall(ctx);
                if(rows.stream().anyMatch(r->r.itemId()<=0 || !Double.isFinite(r.recallScore())
                        || r.channel()!=channel.channel())) throw new IllegalStateException();
                var ids=rows.stream().sorted(Comparator.comparingDouble(RecallItem::recallScore).reversed()
                        .thenComparingLong(RecallItem::itemId)).map(r->Long.toString(r.itemId())).distinct().limit(100).toList();
                if (rows.stream().map(RecallItem::itemId).distinct().count()>100) throw new IllegalStateException();
                return new Side(ids.isEmpty()?"EMPTY":"OK",ids,rows.size(),(System.nanoTime()-started)/1000);
            });
        } catch(RejectedExecutionException busy) {
            return CompletableFuture.completedFuture(new Side("BUSY",List.of()));
        }
    }

    private Side await(Future<Side> job,long end) {
        try { return job.get(Math.max(0,end-System.nanoTime()),TimeUnit.NANOSECONDS); }
        catch(InterruptedException interrupted) {
            job.cancel(true);
            Thread.currentThread().interrupt();
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        } catch(TimeoutException late) {
            job.cancel(true);
            return new Side("TIMEOUT",List.of());
        } catch(ExecutionException unavailable) { return new Side("FAILED",List.of()); }
    }

    @PreDestroy void stop() { pool.shutdownNow(); }
}
