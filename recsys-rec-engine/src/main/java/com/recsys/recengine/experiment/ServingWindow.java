package com.recsys.recengine.experiment;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallExplain;
import com.recsys.common.recall.RecallItem;
import com.recsys.common.recall.ServingSnapshot;
import com.recsys.common.recall.ServingSnapshot.Lane;
import com.recsys.rank.RankRouter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 按进程保留最近五个自然分钟的计数，不保存主体、候选、查询、分数或请求参数。 */
@Component
@ConditionalOnProperty(prefix="recsys.experiment.versions", name={"enabled","model-admission"}, havingValue="true")
public final class ServingWindow {
    private static final int MINUTES=5;
    private static final class Bucket {
        final long minute;
        final Map<RecallChannel,long[]> lanes = new EnumMap<>(RecallChannel.class);
        long requested;
        long served;
        String artifact;
        boolean mixed;
        Bucket(long minute) { this.minute=minute; }
    }

    private final Clock clock;
    private final String release;
    private final Bucket[] ring = new Bucket[MINUTES];

    @Autowired
    public ServingWindow(@Value("${recsys.feature.release}") String release) { this(release,Clock.systemUTC()); }

    ServingWindow(String release,Clock clock) {
        this.release=release;
        this.clock=clock;
    }

    private Bucket bucket() {
        long minute=clock.instant().getEpochSecond()/60;
        int slot=Math.floorMod(minute,MINUTES);
        if (ring[slot]==null || ring[slot].minute!=minute) ring[slot]=new Bucket(minute);
        return ring[slot];
    }

    /** 多路候选在同一请求内去重，独有候选的分母也是该路的去重候选。 */
    public void recall(RecallExplain explain,List<RecallItem> items) {
        var counts = new EnumMap<RecallChannel,long[]>(RecallChannel.class);
        explain.perChannel().keySet().forEach(c -> counts.put(c,new long[]{1,explain.onTime(c)?1:0,0,0}));
        for (var item : items) {
            for (var channel : item.channels()) {
                var a=counts.get(channel);
                if (a!=null) {
                    a[2]++;
                    if (item.channels().size()==1) a[3]++;
                }
            }
        }
        synchronized (this) {
            var target=bucket();
            counts.forEach((channel,values) -> {
                long[] a=target.lanes.computeIfAbsent(channel, ignored -> new long[4]);
                for (int i=0;i<a.length;i++) a[i]+=values[i];
            });
        }
    }

    /** 只在正常编排的真实排序完成后调用。影子、探针、调试和未执行排序的缓存命中不进分母。 */
    public synchronized void rank(RankRouter.Decision decision) {
        if (!"onnx".equals(decision.requested())) return;
        var b=bucket();
        b.requested++;
        if ("onnx".equals(decision.served()) && "ok".equals(decision.reason()) && decision.artifact()!=null
                && !decision.items().isEmpty()) {
            if (b.artifact!=null && !b.artifact.equals(decision.artifact())) b.mixed=true;
            b.artifact=decision.artifact();
            b.served++;
        }
    }

    /** 按数据库查询时刻裁剪窗口，混版桶不计为目标模型命中。 */
    synchronized ServingSnapshot snapshot(String scope,String instance,String artifact,long members,long ready,long now) {
        long requested=0,adopted=0;
        long start=now/60-MINUTES+1;
        var lanes=new TreeMap<String,Lane>();
        for (var b : ring) {
            if (b==null || b.minute<start || b.minute>now/60) continue;
            requested+=b.requested;
            if (!b.mixed && artifact.equals(b.artifact)) adopted+=b.served;
            b.lanes.forEach((channel,a) -> lanes.merge(channel.name(),new Lane(a[0],a[1],a[2],a[3]),
                    (x,y) -> new Lane(x.requested()+y.requested(),x.onTime()+y.onTime(),
                            x.returned()+y.returned(),x.unique()+y.unique())));
        }
        return new ServingSnapshot(1,scope,instance,release,artifact,start*60,now,members,ready,requested,adopted,
                requested-adopted,Map.copyOf(lanes));
    }
}
