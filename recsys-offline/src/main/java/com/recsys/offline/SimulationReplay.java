package com.recsys.offline;

import com.recsys.common.ad.billing.GspPrice;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.common.error.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.*;

/** 只读单槽 CPC 反事实模拟。匿名簇在整个窗口中一起抽样，所有模拟计数仅属于一次纯计算。 */
public final class SimulationReplay {
    private SimulationReplay() {}
    private static final int REPS=200;
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private record Stratum(long firstDay,int segment) {}
    private record Cluster(int ordinal,Integer inclusion,int segment) {}
    private record Sample(List<Tick> ticks,List<int[]> strata,int units,boolean limited,int fallback,int missing) {}
    private record Tick(Opportunity row,int cluster,long day,double weight,boolean active,double elapsed) {}
    private record Offer(Tick tick,long charge) {}
    private record Inputs(long daily,long bid,int cap) {}

    /** 发布和执行分别核对轨迹边界、概率单位、匿名簇一致性与最大成本。 */
    public static void validate(Snapshot source) {
        SimulationSpec.verify(source.manifest());
        var m=source.manifest();
        require(!source.rows().isEmpty() && source.rows().size()<=10000);
        long previous=m.fromMs();
        var members=new HashMap<Long,Opportunity>();
        for(var r:source.rows()) {
            require(r!=null && r.atMs()>=previous && r.atMs()<m.untilMs() && r.unit()>0
                    && r.segment()>=0 && r.segment()<64 && r.organicCount()>=0 && r.organicCount()<=50
                    && r.duplicatePosition()>=0 && r.duplicatePosition()<=r.organicCount()
                    && (r.inclusionPpm()==null || r.inclusionPpm()>=50000 && r.inclusionPpm()<=1000000)
                    && (m.frame()!=Frame.CENSUS || r.inclusionPpm()==null || r.inclusionPpm()==1000000)
                    && probability(r.clickPpm()) && probability(r.conversionPpm())
                    && r.qualityPpm()>=0 && r.qualityPpm()<=1000000 && r.relevancePpm()>=0 && r.relevancePpm()<=1000000
                    && r.rivalRankMicros()>=0 && r.rivalRankMicros()<=1000000000000L);
            var first=members.putIfAbsent(r.unit(),r);
            require(first==null || first.segment()==r.segment() && Objects.equals(first.inclusionPpm(),r.inclusionPpm()));
            previous=r.atMs();
        }
    }

    private static boolean probability(Integer ppm) {return ppm==null || ppm>=0 && ppm<=1000000;}
    private static void require(boolean ok) {if(!ok) throw new PublicErrorException(ErrorCode.BAD_REQUEST);}

    /** 按首次出现的上海日和受众分层。选择整个用户轨迹，以免在跨日覆盖与频控上把一人拆成多人。 */
    private static Sample sample(Snapshot source,Policy p,long seed) {
        var m=source.manifest();
        boolean limited=m.frame()==Frame.WINNERS_ONLY || m.frame()==Frame.UNKNOWN ||
                (m.frame()==Frame.SAMPLED && source.rows().stream().anyMatch(r->r.inclusionPpm()==null));
        var ids=new LinkedHashMap<Long,Cluster>();
        var strata=new LinkedHashMap<Stratum,List<Cluster>>();
        for(var row:source.rows()) if(!ids.containsKey(row.unit())) {
            var member=new Cluster(ids.size(),row.inclusionPpm(),row.segment());
            ids.put(row.unit(),member);
            long firstDay=Instant.ofEpochMilli(row.atMs()).atZone(ZONE).toLocalDate().toEpochDay();
            strata.computeIfAbsent(new Stratum(firstDay,row.segment()),k->new ArrayList<>()).add(member);
        }
        var selected=new int[ids.size()];
        Arrays.fill(selected,-1);
        var weights=new double[ids.size()];
        var groups=new ArrayList<int[]>();
        var random=new SplittableRandom(seed);
        int units=0;
        for(var group:strata.values()) {
            int size=group.size();
            int n=limited?size:(size*m.sampleBps()+9999)/10000;
            var chosen=new int[n];
            for(int i=0;i<n;i++) {
                Collections.swap(group,i,i+random.nextInt(size-i));
                var cluster=group.get(i);
                chosen[i]=units;
                selected[cluster.ordinal()]=units;
                double inclusion=m.frame()==Frame.SAMPLED && !limited?cluster.inclusion()/1_000_000d:1;
                weights[units++]=(double)size/n/inclusion;
            }
            groups.add(chosen);
        }
        int missing=0,fallback=0;
        var ticks=new ArrayList<Tick>();
        for(var r:source.rows()) {
            int cluster=selected[ids.get(r.unit()).ordinal()];
            if(cluster<0) continue;
            if(r.fallback()) fallback++;
            if(r.clickPpm()==null || r.conversionPpm()==null) missing++;
            var date=Instant.ofEpochMilli(r.atMs()).atZone(ZONE);
            var midnight=date.toLocalDate().atStartOfDay(ZONE);
            long start=Math.max(p.startMs(),midnight.plusHours(p.startHour()).toInstant().toEpochMilli());
            long stop=Math.min(p.endMs(),midnight.plusHours(p.endHour()).toInstant().toEpochMilli());
            boolean active=r.eligible() && r.atMs()>=start && r.atMs()<stop;
            // 每分钟放开下一小段可用预算。计费前仍检查整天剩余额度。
            double elapsed=active?Math.min(1,((r.atMs()-start)/60000+1)*60000d/(stop-start)):0;
            ticks.add(new Tick(r,cluster,date.toLocalDate().toEpochDay(),weights[cluster],active,elapsed));
        }
        return new Sample(ticks,groups,units,limited,fallback,missing);
    }

    private static Inputs inputs(Policy p,String daily,String bid,int cap) {
        long limit=Math.min(Math.min(p.advertiserLimit(),p.campaignLimit()),Math.min(p.groupLimit(),CampaignBook.micros(daily)));
        return new Inputs(limit,CampaignBook.micros(bid),cap);
    }

    /** 与实际 GSP 使用同一量化函数。出现并列时保守地让竞争方胜出，没有对手时使用保留价。 */
    private static List<Offer> offers(Manifest m,Sample sample,Inputs s) {
        var replay=new ArrayList<Offer>();
        var bid=BigDecimal.valueOf(s.bid,6);
        var floor=BigDecimal.valueOf(m.floorMicros(),6);
        var step=BigDecimal.valueOf(m.incrementMicros(),6);
        for(var tick:sample.ticks) {
            var r=tick.row;
            long cost=0;
            if(tick.active && r.clickPpm()!=null && s.bid>=m.floorMicros()) {
                var factor=BigDecimal.valueOf(r.clickPpm(),6).multiply(BigDecimal.valueOf(r.qualityPpm(),6))
                        .multiply(BigDecimal.valueOf(r.relevancePpm(),6));
                var rival=BigDecimal.valueOf(r.rivalRankMicros(),6);
                var rank=bid.multiply(factor);
                if(rank.compareTo(rival)>0 && rank.compareTo(floor)>=0) {
                    var threshold=r.rivalRankMicros()==0?floor:rival;
                    long price=new GspPrice(threshold,factor,step,floor,bid).amount().movePointRight(6).longValueExact();
                    cost=Math.max(1,Math.round(price*tick.weight));
                }
            }
            replay.add(new Offer(tick,cost));
        }
        return replay;
    }

    /** 每个重抽到的用户副本独立拥有频控和覆盖标记，同一副本的跨天覆盖只算一次。 */
    private static Forecast simulate(Sample sample,List<Offer> rows,Inputs inputs,long seed,boolean bootstrap) {
        var random=new SplittableRandom(seed);
        int[] copies=new int[sample.units],offset=new int[sample.units];
        if(bootstrap) {
            for(var group:sample.strata) for(int ignored:group) copies[group[random.nextInt(group.length)]]++;
        } else Arrays.fill(copies,1);
        for(int i=1;i<sample.units;i++) offset[i]=offset[i-1]+copies[i-1];
        var seen=new boolean[sample.units];
        int[] frequency=new int[sample.units];
        long day=-1,daySpend=0,total=0;
        double opportunities=0,eligible=0,wins=0,reach=0,clicks=0,conversions=0,capped=0,paced=0,duplicate=0,unavailable=0;
        double expectedClicks=0,expectedConversions=0;
        for(var candidate:rows) {
            var tick=candidate.tick;
            var r=tick.row;
            if(day!=tick.day) {
                day=tick.day;
                daySpend=0;
                Arrays.fill(frequency,0);
            }
            for(int index=0;index<copies[tick.cluster];index++) {
                double w=tick.weight;
                double click=random.nextDouble(),conversion=random.nextDouble();
                int instance=offset[tick.cluster]+index;
                opportunities+=w;
                if(!tick.active) continue;
                eligible+=w;
                if(r.clickPpm()==null) {unavailable+=w;continue;}
                if(frequency[instance]>=inputs.cap) {capped+=w;continue;}
                if(candidate.charge==0) continue;
                // FEED 固定位置 2，前面必须有自然项且尚未展示同一物品。后面的同一自然项会被去重。
                if(r.organicCount()==0 || r.duplicatePosition()==1) {duplicate+=w;continue;}
                long available=Math.min(inputs.daily,(long)(tick.elapsed*inputs.daily));
                if(candidate.charge>available-daySpend) {paced+=w;continue;}
                frequency[instance]++;
                wins+=w;
                if(!seen[instance]) {seen[instance]=true;reach+=w;}
                double p=r.clickPpm()/1_000_000d;
                double q=r.conversionPpm()==null?0:r.conversionPpm()/1_000_000d;
                expectedClicks+=w*p;
                expectedConversions+=w*p*q;
                if(click<p) {
                    clicks+=w;
                    daySpend+=candidate.charge;
                    total=Math.addExact(total,candidate.charge);
                    if(conversion<q) conversions+=w;
                }
            }
        }
        return new Forecast(Math.round(opportunities),Math.round(eligible),Math.round(wins),Math.round(reach),
                Math.round(clicks),Math.round(conversions),total,Math.round(capped),Math.round(paced),Math.round(duplicate),
                Math.round(unavailable),expectedClicks,expectedConversions);
    }

    private static Range range(List<Forecast> series,ToLongFunction<Forecast> getter) {
        long[] values=series.stream().mapToLong(getter).sorted().toArray();
        return new Range(values[4],values[99],values[194]);
    }

    /** 每八轮检查一次所有权，不允许撤销、过期或已被接管的任务继续发布结果。 */
    public static Report run(Snapshot source,Frozen frozen,BooleanSupplier active) {
        validate(source);
        var m=source.manifest();
        var s=frozen.scenario();
        var p=frozen.policy();
        SimulationSpec.verify(m,s);
        require(frozen.snapshotSha()!=null && frozen.snapshotSha().matches("[0-9a-f]{64}") && p!=null && p.bookId()!=null
                && p.advertiserLimit()>=0 && p.campaignLimit()>=0 && p.groupLimit()>=0 && p.startMs()<p.endMs()
                && p.startHour()>=0 && p.endHour()<=24 && p.startHour()<p.endHour());
        var sample=sample(source,p,s.seed());
        var scenario=inputs(p,s.daily(),s.bid(),s.cap());
        var rows=offers(m,sample,scenario);
        var point=simulate(sample,rows,scenario,s.seed(),false);
        var rng=new SplittableRandom(~s.seed());
        var series=new ArrayList<Forecast>(REPS);
        for(int i=0;i<REPS;i++) {
            if((i%8==0 || i==REPS-1) && (!active.getAsBoolean() || Thread.currentThread().isInterrupted()))
                throw new java.util.concurrent.CancellationException();
            series.add(simulate(sample,rows,scenario,rng.nextLong(),true));
        }
        var interval=new Intervals("DAY_SEGMENT_USER_CLUSTER",REPS,range(series,Forecast::wins),range(series,Forecast::reach),
                range(series,Forecast::clicks),range(series,Forecast::conversions),range(series,Forecast::spendMicros));
        var flags=new ArrayList<>(List.of("CPC_ONLY","FEED_SLOT_2","LINEAR_PACING","NO_LIVE_COMPETITOR_RESPONSE"));
        if(sample.limited) flags.add(m.frame()==Frame.WINNERS_ONLY?"WINNERS_ONLY":"MISSING_INCLUSION");
        if(sample.fallback>0) flags.add("FALLBACK_MODEL");
        if(sample.missing>0) flags.add("INCOMPLETE_MODEL");
        if(sample.strata.stream().anyMatch(stratum->stratum.length==1)) flags.add("SINGLETON_STRATA");
        if(scenario.daily<CampaignBook.micros(s.daily())) flags.add("INHERITED_BUDGET");
        Comparison comparison=null;
        var b=m.holdout();
        if(b!=null && !sample.limited) {
            var historic=inputs(p,b.daily(),b.bid(),b.cap());
            var reference=simulate(sample,offers(m,sample,historic),historic,s.seed(),false);
            long spend=CampaignBook.micros(b.spend());
            comparison=new Comparison(b.opportunities(),b.wins(),b.reach(),b.clicks(),b.conversions(),spend,
                    reference.wins()-b.wins(),reference.reach()-b.reach(),reference.clicks()-b.clicks(),
                    reference.conversions()-b.conversions(),reference.spendMicros()-spend);
        } else flags.add("NO_COMPARABLE_HOLDOUT");
        return new Report(sample.limited?"RESTRICTED_REPLAY":"WEIGHTED_SCENARIO",frozen.snapshotSha(),
                scenario.daily,source.rows().size(),rows.size(),sample.units,sample.strata.size(),sample.fallback,
                sample.missing,m.expiresMs(),flags,point,interval,comparison);
    }
}
