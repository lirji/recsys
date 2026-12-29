package com.recsys.ad.trade;

import com.recsys.ad.persistence.model.TrialRows.Policy;
import com.recsys.ad.persistence.model.TrialRows.Unit;

import java.util.*;

/** 按验证用户而非展示次数计算逆概率加权增量。由事前冻结分数分段，同分一次积分。 */
public final class TrialEvaluation {
    private static final int REPEATS=400;
    private static final int MAX_USERS=50_000;
    private TrialEvaluation() {}

    public record Interval(double value,double lower,double upper) {}
    public record Segment(String name,int users,int treatment,int control,Double effect) {}
    public record Estimates(Interval effect,Interval auuc,Interval qini,List<Segment> segments,
                            double expectedCostMicros,Double incrementalCostMicros) {}
    public record Report(String trial,String modelSha,int treatmentBps,int enrolled,int validation,int treatment,int control,
                         int treatedPositive,int controlPositive,int missing,int immature,long opportunities,long visible,
                         long charged,long costMicros,List<String> blockers,Estimates estimates) {}
    private record Result(double effect,double auuc,double qini) {}

    /** 不使用归因转化反推对照阴性，不合并训练用户。预算和展示异常在两套样本上都拦截。 */
    static Report evaluate(Policy p,List<Unit> rows,long now) {
        Set<String> blocks=new TreeSet<>();
        if(rows.size()>MAX_USERS) blocks.add("LIMIT");
        if(p.admission() || now<p.endMs()) blocks.add("OPEN_ENROLLMENT");
        if(p.treatmentBps()<500 || p.treatmentBps()>9500) blocks.add("OVERLAP");
        int missing=0,immature=0,treatment=0,positive=0,baseline=0;
        long opportunities=0,visible=0,charged=0,cost=0;
        List<Unit> sample=new ArrayList<>();
        for(Unit u:rows) {
            if(u.result()==null) missing++;
            if(u.matureMs()>now) immature++;
            if(u.opportunities()<1 || u.pending()!=0 || u.charged()+u.released()!=u.reserved()
                    || u.charged()>u.visible() || u.visible()>u.reserved() || u.reserved()>u.opportunities()
                    || u.charged()==0 && u.costMicros()!=0) blocks.add("UNSETTLED");
            if(!u.treatment() && (u.reserved()!=0 || u.visible()!=0 || u.charged()!=0 || u.costMicros()!=0))
                blocks.add("CONTROL_ACTIVITY");
            if(!u.validation()) continue;
            sample.add(u);
            opportunities=Math.addExact(opportunities,u.opportunities());
            visible=Math.addExact(visible,u.visible());
            charged=Math.addExact(charged,u.charged());
            cost=Math.addExact(cost,u.costMicros());
            if(u.treatment()) {
                treatment++;
                if(Boolean.TRUE.equals(u.result())) positive++;
            } else if(Boolean.TRUE.equals(u.result())) baseline++;
        }
        int n=sample.size(),control=n-treatment;
        if(immature>0) blocks.add("IMMATURE");
        if(missing>0) blocks.add("MISSING_OUTCOME");
        if(positive==0 || baseline==0) blocks.add("NO_POSITIVE");
        if(visible==0) blocks.add("NO_TREATMENT_DELIVERY");
        if(Math.min(treatment,control)<p.minimumArm()) blocks.add("LOW_SAMPLE");
        if(n==0 || Math.abs(10000L*treatment-(long)p.treatmentBps()*n)>(long)p.toleranceBps()*n)
            blocks.add("RATIO_MISMATCH");
        return new Report(p.trial(),p.modelSha(),p.treatmentBps(),rows.size(),n,treatment,control,positive,baseline,
                missing,immature,opportunities,visible,charged,cost,List.copyOf(blocks),
                blocks.isEmpty()?estimate(sample,p.treatmentBps()/10000d,cost):null);
    }

    private static Estimates estimate(List<Unit> sample,double propensity,long cost) {
        sample.sort(Comparator.comparingInt(Unit::scorePpm).reversed());
        int n=sample.size();
        double[] contribution=new double[n];
        for(int i=0;i<n;i++) {
            Unit row=sample.get(i);
            contribution[i]=!row.result()?0:row.treatment()?1/propensity:-1/(1-propensity);
        }
        int[] weights=new int[n];
        Arrays.fill(weights,1);
        var observed=curve(sample,contribution,weights);
        // 只改变每个验证用户出现的次数，既有用户分组、分数、成本和观察结果不可拆分。
        var random=new SplittableRandom(0x5245535953L);
        var effects=new double[REPEATS];
        var areas=new double[REPEATS];
        var qini=new double[REPEATS];
        for(int b=0;b<REPEATS;b++) {
            Arrays.fill(weights,0);
            for(int j=0;j<n;j++) weights[random.nextInt(n)]++;
            var point=curve(sample,contribution,weights);
            effects[b]=point.effect();
            areas[b]=point.auuc();
            qini[b]=point.qini();
        }
        double expected=cost/propensity/n;
        return new Estimates(interval(observed.effect(),effects),interval(observed.auuc(),areas),
                interval(observed.qini(),qini),List.of(segment(sample,contribution,true),segment(sample,contribution,false)),
                expected,observed.effect()>0?expected/observed.effect():null);
    }

    private static Segment segment(List<Unit> sample,double[] contribution,boolean positive) {
        int users=0,treated=0;
        double total=0;
        for(int i=0;i<sample.size();i++) {
            var row=sample.get(i);
            if((row.scorePpm()>0)!=positive) continue;
            users++;
            if(row.treatment()) treated++;
            total+=contribution[i];
        }
        return new Segment(positive?"POSITIVE":"NON_POSITIVE",users,treated,users-treated,
                treated==0 || treated==users?null:total/users);
    }

    /** 横轴为已覆盖用户比例，纵轴为全体验证用户人均累计增量。Qini 减去随机排序的三角面积。 */
    private static Result curve(List<Unit> rows,double[] contribution,int[] weights) {
        int n=rows.size(),k=0;
        double cumulative=0,area=0;
        while(k<n) {
            int bucket=rows.get(k).scorePpm(),width=0;
            double before=cumulative;
            do {
                cumulative+=weights[k]*contribution[k];
                width+=weights[k++];
            } while(k<n && rows.get(k).scorePpm()==bucket);
            area+=(before+cumulative)*.5*width/n/n;
        }
        double delta=cumulative/n;
        return new Result(delta,area,area-.5*delta);
    }

    private static Interval interval(double value,double[] bootstrap) {
        Arrays.sort(bootstrap);
        return new Interval(value,bootstrap[(int)Math.ceil(.025*REPEATS)-1],bootstrap[(int)Math.ceil(.975*REPEATS)-1]);
    }
}
