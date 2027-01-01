package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.rank.FeatureAssembler;
import org.springframework.boot.ApplicationArguments;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** 只消费已绑定的可见交付与测量侧表。不导出主体、物品、动作编号及原始播放区间。 */
@Component
public final class ObjectiveSamplesJob implements OfflineJob {
    static final String NAME="objective-samples";
    private static final long DAY=86_400_000L;
    private static final int LIMIT=32*1024*1024;
    private static final ObjectMapper JSON=new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS);

    /** 播放片段为内容时间轴的左闭右开区间，而非客户端停留时间。 */
    record Play(String event,long at,long fromMs,long toMs) {}
    record Observation(String exposure,String user,String item,boolean playMeasured,Long durationMs,List<Play> plays,
                       boolean favoriteMeasured,Long favoriteAt) {}
    record Retention(String user,long origin,boolean measured,Long returnedAt) {}
    record Targets(int schema,String observations,String scope,String dataset,String features,String source,
                   String approval,long trainUntil,Long fitUntil,long calibrateUntil,long watermark,boolean holesClosed,
                   List<Observation> labels,List<Retention> retention) {
        Targets(int schema,String observations,String scope,String dataset,String features,String source,
                String approval,long trainUntil,long calibrateUntil,long watermark,boolean holesClosed,
                List<Observation> labels,List<Retention> retention) {
            this(schema,observations,scope,dataset,features,source,approval,trainUntil,null,calibrateUntil,
                    watermark,holesClosed,labels,retention);
        }
    }
    record Row(String split,List<Double> dense,String length, int click,Integer play,Double watched,
               Integer completed,Integer favorite) {}
    record Windows(List<Long> boundaries,long horizon,List<Integer> skipped) {}
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Samples(int schema,String scope,String dataset,String source,String features,String observations,String targets,
                   List<String> order,List<Row> rows,int embargoed,int retained,int retentionUsers,int uniqueUsers,Windows windows) {}

    /** 使用独立入口，旧 click/like 样本、模型和目录不变。 */
    @Override public String name() { return NAME; }

    /** 外部摘要分别绑定两个输入。只有额外授权的实测侧表能与正式输入配对。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        var frozen=FrozenFeedback.read(args);
        String digest=JobArguments.text(args,"targets-sha256","");
        Path file=Path.of(JobArguments.text(args,"targets",""));
        Path out=Path.of(JobArguments.text(args,"output",""));
        require(digest.matches("[a-f0-9]{64}") && file.isAbsolute() && file.normalize().equals(file)
                && Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) && out.isAbsolute()
                && out.normalize().equals(out) && Files.isDirectory(out.getParent(),LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(out,LinkOption.NOFOLLOW_LINKS));
        require("SANDBOX".equals(frozen.plan().source())
                || digest.equals(System.getenv("RECSYS_VERIFIED_OBJECTIVES_SHA256")));
        Samples samples;
        try(var s=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes=s.readNBytes(LIMIT+1);
            require(bytes.length<=LIMIT && digest.equals(ExperimentReportBinding.digest(bytes)));
            var tree=JSON.readValue(bytes,com.fasterxml.jackson.databind.node.ObjectNode.class);
            // 保持 v1 侧表严格解析，只有 v2 能指定内部拟合边界。
            if(tree.path("schema").asInt()==1) {
                require(!tree.has("fitUntil"));
                tree.putNull("fitUntil");
            }
            var targets=JSON.treeToValue(tree,Targets.class);
            samples=build(frozen,targets,digest,JobArguments.longInteger(args,"cutoff",0));
        } catch(IOException|IllegalArgumentException|ArithmeticException|NullPointerException ex) {
            // 解析异常可能包含样本片段，失败不回显。
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
        Path temp=Files.createTempFile(out.getParent(),".objectives-",".partial");
        try {
            Files.write(temp,JSON.writeValueAsBytes(samples));
            Files.createLink(out,temp);
        } finally { Files.deleteIfExists(temp); }
    }

    /** 训练、校准、留出分区严格按可见时间切分，标签窗口跨界的行丢弃并单列。 */
    static Samples build(FrozenFeedback f,Targets t,String digest,long cutoff) {
        var plan=f.plan();
        require(t!=null && (t.schema==1 && t.fitUntil==null || t.schema==2 && t.fitUntil!=null
                && t.trainUntil<t.fitUntil && t.fitUntil<t.calibrateUntil) && f.hash().equals(t.observations) && plan.scope().equals(t.scope)
                && plan.source().equals(t.source) && token(t.features) && token(t.approval) && t.holesClosed
                && t.trainUntil>plan.start() && t.trainUntil<t.calibrateUntil && t.calibrateUntil<plan.end()
                && t.watermark>=plan.end()+plan.horizon() && t.watermark<=Math.multiplyExact(cutoff,1000L)
                && t.labels!=null && t.retention!=null);
        var rows=f.trainingRows(t.scope,t.dataset,cutoff);
        var labels=new HashMap<String,Observation>();
        for(var item:t.labels) {
            require(item!=null && item.plays!=null && item.plays.size()<=2048 && token(item.exposure));
            var old=labels.putIfAbsent(item.exposure,item);
            require(old==null || old.equals(item));
        }
        var origins=new HashMap<String,Long>();
        var eventOwners=new HashMap<String,String>();
        List<Row> output=new ArrayList<>();
        int skipped=0;
        var omitted=new Integer[]{0,0,0};
        boolean four=t.schema==2;
        for(var row:rows) {
            var e=row.fact();
            origins.merge(e.user(),e.at(),Math::min);
            long end=e.at()+plan.horizon();
            String split=e.at()<t.trainUntil?"train":e.at()>=t.calibrateUntil?"test":
                    !four?"calibrate":e.at()<t.fitUntil?"calibration_fit":"calibration_select";
            boolean embargoed=e.at()<t.trainUntil && end>t.trainUntil
                    || four && e.at()<t.fitUntil && end>t.fitUntil || e.at()<t.calibrateUntil && end>t.calibrateUntil;
            Observation label=labels.remove(e.id());
            Integer play=null, favorite=null, completed=null;
            Double watched=null;
            String length="UNKNOWN";
            if(label!=null) {
                require(e.item().equals(label.item) && e.user().equals(label.user));
                if(label.durationMs!=null) {
                    require(label.durationMs>0 && label.durationMs<=DAY);
                    length=label.durationMs<60_000?"SHORT":label.durationMs<600_000?"MID":"LONG";
                }
                var click=row.firstClick();
                require(label.plays.isEmpty() || label.playMeasured && click!=null);
                require(label.favoriteAt==null || label.favoriteMeasured && click!=null
                        && label.favoriteAt>=click && label.favoriteAt<end);
                if(click!=null) {
                    if(label.favoriteMeasured) favorite=label.favoriteAt==null?0:1;
                    if(label.playMeasured) play=label.plays.isEmpty()?0:1;
                    if(!label.plays.isEmpty()) {
                        long played=watched(label,click,end,eventOwners);
                        if(label.durationMs!=null) {
                            require(played>0);
                            watched=(double)played/label.durationMs;
                            completed=played==label.durationMs?1:0;
                        }
                    }
                }
            }
            if(embargoed) {
                // 每行按起始窗口计一次，即使长归因窗越过多个边界。
                omitted[split.equals("train")?0:split.equals("calibration_fit")?1:2]++;
                skipped++;
                continue;
            }
            output.add(new Row(split,row.dense(),length,row.firstClick()==null?0:1,play,watched,completed,favorite));
        }
        require(labels.isEmpty() && !output.isEmpty());
        // 按首次可见起算的第七日仅作保护指标，同一人最多贡献一次，未成熟或未观测不能记为流失。
        Set<String> measured=new HashSet<>();
        int retained=0,total=0;
        for(var r:t.retention) {
            require(r!=null && measured.add(r.user) && Objects.equals(origins.get(r.user),r.origin));
            long end=Math.addExact(r.origin,8*DAY);
            require(r.returnedAt==null || r.measured && r.returnedAt>=end-DAY && r.returnedAt<end && r.returnedAt<t.watermark);
            if(!r.measured || t.watermark<end) continue;
            total++;
            if(r.returnedAt!=null) retained++;
        }
        return new Samples(t.schema,t.scope,t.dataset,t.source,t.features,t.observations,digest,FeatureAssembler.FEATURE_ORDER,
                List.copyOf(output),skipped,retained,total,origins.size(),
                four?new Windows(List.of(plan.start(),t.trainUntil,t.fitUntil,t.calibrateUntil,plan.end()),
                        plan.horizon(),List.of(omitted)):null);
    }

    /** 重投、拖动和多设备重叠只算区间并集，长内容不会按秒数压倒短内容。 */
    private static long watched(Observation label,long click,long end,Map<String,String> owners) {
        var events=new HashMap<String,Play>();
        for(Play p:label.plays) {
            require(p!=null && token(p.event) && p.at>=click && p.at<end && p.fromMs>=0 && p.toMs>p.fromMs && p.toMs<=DAY);
            var owner=owners.putIfAbsent(p.event,label.exposure);
            var previous=events.putIfAbsent(p.event,p);
            require((owner==null || owner.equals(label.exposure)) && (previous==null || previous.equals(p)));
        }
        long cursor=0,total=0;
        for(var p:events.values().stream().sorted(Comparator.comparingLong(Play::fromMs)).toList()) {
            long to=label.durationMs==null?p.toMs:Math.min(label.durationMs,p.toMs);
            total+=Math.max(0,to-Math.max(cursor,p.fromMs));
            cursor=Math.max(cursor,to);
        }
        return total;
    }

    private static boolean token(String value) { return value!=null && value.matches("[a-zA-Z0-9_][a-zA-Z0-9_.:-]{0,127}"); }
    private static void require(boolean ok) {
        if(!ok) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
