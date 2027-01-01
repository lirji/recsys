package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.DefaultApplicationArguments;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.recsys.offline.ExperimentReportBinding.digest;

/** 事前登记的单次读数。先验证同策略两臂，再核对仅改变排序的实验。无发布或更改分流能力。 */
public final class VerifiedExperimentJob implements OfflineJob {
    static final String NAME="verified-experiment";
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    record Period(String version,long start,long end,String deployment) {}
    record Design(int schema,String experiment,String approval,String scope,String source,String scene,
                  long registered,String dataset,String policy,String build,String modelSha,String fixedLayers,
                  Period aa,Period ab,int preDays,long horizon,int minUsers,double alpha,double power,
                  double mde,double maxFallback,double maxContamination,int treatmentBps,double baselineCtr,
                  double designEffect,double srmAlpha,double aaMargin,long maxP95Ms,double maxErrorRate,double minCovariates) {}
    record Request(String id,String user,String arm,String version,String fixedLayers,String member,long at,
                   long durationMs,boolean success,List<String> exposures) {}
    record Execution(String observations,String deployment,long effectiveFrom,long effectiveTo,
                     int expectedRequests,List<String> members,List<Request> requests) {}
    record Trial(String design,int schema,String run,long sealed,Execution aa,Execution ab) {}
    record Authorization(String trial,String design,String aa,String ab) {}
    private record Readout(Map<String,Object> values,Set<String> blockers) {}

    /** 旧的 ab-evidence 保持诊断语义，二者没有自动晋级通道。 */
    @Override public String name() { return NAME; }

    /** 入口只接收本次冻结目录和摘要，真实来源另需预注册、读数与两份观测的独立授权。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        var pins=new Authorization(System.getenv("RECSYS_VERIFIED_EXPERIMENT_SHA256"),
                System.getenv("RECSYS_VERIFIED_DESIGN_SHA256"),System.getenv("RECSYS_VERIFIED_AA_OBSERVATIONS_SHA256"),
                System.getenv("RECSYS_VERIFIED_OBSERVATIONS_SHA256"));
        execute(Path.of(JobArguments.text(args,"trial-dir","")),JobArguments.text(args,"trial-sha256",""),pins);
    }

    /** 无论成功还是业务阻断都完整保留两段分母、命中、保护指标和拒绝原因。技术错误不生成报告。 */
    void execute(Path root,String pin,Authorization pins) throws IOException {
        try {
            check(root.isAbsolute() && root.normalize().equals(root) && Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS));
            Trial trial=load(root.resolve("trial.json"),pin,Trial.class,32<<20);
            Design d=load(root.resolve("design.json"),trial.design(),Design.class,64<<10);
            check(trial.schema()==1 && token(trial.run()) && trial.sealed()>=Math.addExact(d.ab().end(),d.horizon()));
            validate(d);
            boolean formal="VERIFIED_VISIBLE".equals(d.source());
            check(!formal || (pin.equals(pins.trial()) && trial.design().equals(pins.design())));
            var aa=feedback(root,"aa",trial.aa(),pins.aa(),true);
            var ab=feedback(root,"ab",trial.ab(),pins.ab(),false);
            var first=measure(aa,d,trial.aa(),true,trial.sealed());
            var second=measure(ab,d,trial.ab(),false,trial.sealed());
            var blockers=new TreeSet<String>();
            first.blockers().forEach(v->blockers.add("AA_"+v));
            second.blockers().forEach(v->blockers.add("AB_"+v));
            // 两期正式曝光必须独立。预实验协变量仅使用各期开始前已成熟的可见和点击。
            var ids=new HashSet<String>();
            for(var e:aa.result().eligible().values()) if(e.at()>=d.aa().start()) ids.add(e.id());
            if(ab.result().eligible().values().stream().anyMatch(e->e.at()>=d.ab().start() && ids.contains(e.id())))
                blockers.add("REUSED_EXPOSURE");
            var result=new TreeMap<String,Object>();
            result.put("schema",1);
            result.put("run",trial.run());
            result.put("experiment",d.experiment());
            result.put("source",d.source());
            result.put("design",trial.design());
            result.put("trial",pin);
            result.put("aa",first.values());
            result.put("ab",second.values());
            result.put("blockers",blockers);
            result.put("status",!blockers.isEmpty()?"BLOCKED":formal?"REVIEWABLE":"ISOLATED_ONLY");
            // 签名仅证明输入来源与完整性。统计量可供复核，不自动裁定胜负。
            result.put("conclusion","WITHHELD");
            publish(root,JSON.writeValueAsBytes(result));
        } catch(PublicErrorException invalid) {
            throw invalid;
        } catch(Exception invalid) {
            // 不把解析异常中的身份、请求内容或内部路径带到命令输出。
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    private static FrozenFeedback feedback(Path root,String phase,Execution execution,String pin,boolean aa) {
        var args=new DefaultApplicationArguments("--observations="+root.resolve(phase+".json"),
                "--observations-sha256="+execution.observations());
        // 同一请求的重投允许重复引用。两个请求争用一个号时，不能挑一个对自己有利的归属。
        var owners = new HashMap<String,Request>();
        var conflicts = new HashSet<String>();
        for (var r : execution.requests()) {
            for (String id : r.exposures()) {
                var prior = owners.putIfAbsent(id, r);
                if (prior != null && !prior.id().equals(r.id())) conflicts.add(id);
            }
        }
        return FrozenFeedback.read(args,pin,aa,receipt -> {
            var e = receipt.fact();
            var owner = owners.get(e.id());
            return owner != null && !conflicts.contains(e.id()) && owner.success()
                    && owner.user().equals(e.user()) && owner.arm().equals(e.arm())
                    && owner.version().equals(e.version()) && owner.at() <= receipt.issued();
        });
    }

    private static void validate(Design d) {
        check(d.schema()==1 && token(d.approval()) && token(d.experiment()) && hash(d.dataset()) && hash(d.fixedLayers())
                && Set.of("SANDBOX","VERIFIED_VISIBLE").contains(d.source()) && hash(d.modelSha())
                && d.registered()>=0 && d.registered()<d.aa().start() && d.horizon()>0
                && d.aa().start()<d.aa().end() && Math.addExact(d.aa().end(),d.horizon())<=d.ab().start()
                && d.ab().start()<d.ab().end() && !d.aa().version().equals(d.ab().version())
                && hash(d.aa().deployment()) && hash(d.ab().deployment())
                && d.treatmentBps()>0 && d.treatmentBps()<10000
                && d.alpha()>=1e-9 && d.alpha()<.5 && d.power()>.5 && d.power()<1
                && d.srmAlpha()>0 && d.srmAlpha()<1 && d.aaMargin()>0 && d.aaMargin()<1
                && d.baselineCtr()>0 && d.mde()>0 && d.baselineCtr()+d.mde()<1
                && d.designEffect()>=1 && Double.isFinite(d.designEffect())
                && d.maxP95Ms()>0 && rate(d.maxErrorRate()) && rate(d.minCovariates()));
    }

    private static Readout measure(FrozenFeedback f,Design d,Execution exec,boolean aa,long sealed) {
        var p=f.plan();
        var phase=aa?d.aa():d.ab();
        var second=aa?"placebo":"onnx";
        check(p.scope().equals(d.scope()) && p.source().equals(d.source()) && p.scene().equals(d.scene())
                && p.build().equals(d.build()) && p.modelSha().equals(d.modelSha())
                && p.version().equals(phase.version()) && p.start()==phase.start() && p.end()==phase.end()
                && p.watermark()<=sealed && p.preDays()==d.preDays() && p.horizon()==d.horizon()
                && p.minUsers()==d.minUsers() && p.alpha()==d.alpha() && p.power()==d.power() && p.mde()==d.mde()
                && p.maxFallback()==d.maxFallback() && p.maxContamination()==d.maxContamination()
                && f.dataset().equals(d.dataset()) && f.policy().equals(d.policy()));
        var m=new TreeMap<>(f.result().metrics());
        var blockers=new TreeSet<String>();
        for(var code:m.get("blockers").toString().split("[|]")) if(!code.isEmpty()) blockers.add(code);
        for(String invalid:List.of("invalid_arm","wrong_subject_or_item","wrong_arm","late_exposure","late_click",
                "unverified","unmatched","foreign_clicks","excluded_click_traffic","excluded_traffic"))
            if(m.containsKey(invalid)) blockers.add("INVALID_EVIDENCE");
        if(d.minCovariates()==0) blockers.remove("NO_CUPED");
        if(!"MATURE".equals(m.get("window_state"))) blockers.add("WINDOW");
        if(!exec.deployment().equals(phase.deployment()) || exec.effectiveFrom()<0 || exec.effectiveFrom()>p.start()
                || exec.effectiveTo()<p.end() || exec.effectiveTo()>sealed) blockers.add("DEPLOYMENT_GAP");
        var members=new HashSet<>(exec.members());
        check(!members.isEmpty() && members.size()==exec.members().size() && members.stream().allMatch(VerifiedExperimentJob::token));
        var seen=new HashMap<String,Request>();
        var linked=new HashSet<String>();
        var delays=new ArrayList<Long>();
        var first=new HashMap<String,Request>();
        var timings=new HashMap<String,List<Long>>();
        var failed=new HashMap<String,Integer>();
        for(Request r:exec.requests()) {
            check(token(r.id()) && token(r.user()) && ("v1".equals(r.arm()) || second.equals(r.arm()))
                    && r.durationMs()>=0 && r.at()>=p.start() && r.at()<p.end() && r.exposures()!=null);
            var prior=seen.putIfAbsent(r.id(),r);
            if(prior!=null) { check(prior.equals(r)); continue; }
            if(!members.contains(r.member()) || !d.fixedLayers().equals(r.fixedLayers()) || !p.version().equals(r.version()))
                blockers.add("EXECUTION_DRIFT");
            first.merge(r.user(),r,(a,b)->Comparator.comparingLong(Request::at).thenComparing(Request::id).compare(a,b)<0?a:b);
            timings.computeIfAbsent(r.arm(),k->new ArrayList<>()).add(r.durationMs());
            if(!r.success()) failed.merge(r.arm(),1,Integer::sum);
            for(String id:r.exposures()) {
                var e=f.result().eligible().get(id);
                if(!linked.add(id) || e==null || e.at()<p.start())
                    blockers.add("UNBOUND_EXPOSURE");
                else delays.add(e.at()-f.issued(id));
            }
        }
        if(seen.size()!=exec.expectedRequests() || seen.isEmpty()) blockers.add("REQUEST_COUNT");
        if(!linked.equals(f.result().eligible().values().stream().filter(e->e.at()>=p.start())
                .map(AbEvidenceJob.Exposure::id).collect(java.util.stream.Collectors.toSet()))) blockers.add("UNBOUND_EXPOSURE");
        if (m.containsKey("unbound_receipts")) blockers.add("UNBOUND_EXPOSURE");
        m.put("observations",f.hash());
        m.put("deployment",exec.deployment());
        m.put("requests",seen.size());
        m.put("request_replays",exec.requests().size()-seen.size());
        m.put("visible_delay_p95_ms",p95(delays));
        for(String arm:List.of("v1",second)) {
            // 首请求分配与首次合格可见分别报告。未展示、失败及回退用户仍保留在分配分母。
            var assignedUsers = first.values().stream().filter(r -> arm.equals(r.arm())).toList();
            var observed = assignedUsers.stream().map(r -> f.result().units().get(r.user()))
                    .filter(Objects::nonNull).toList();
            m.put(arm+"_assigned_users",assignedUsers.size());
            m.put(arm+"_assigned_visible",observed.stream().mapToLong(AbEvidenceJob.Unit::exposures).sum());
            m.put(arm+"_assigned_clicks",observed.stream().mapToLong(AbEvidenceJob.Unit::clicks).sum());
            var values=timings.getOrDefault(arm,List.of());
            Long latency=p95(values);
            Double errors=values.isEmpty()?null:(double)failed.getOrDefault(arm,0)/values.size();
            m.put(arm+"_p95_ms",latency);
            m.put(arm+"_error_rate",errors);
            m.put(arm+"_requests",values.size());
            if(latency==null || latency>d.maxP95Ms() || errors>d.maxErrorRate()) blockers.add("GUARDRAIL");
            if(m.get(arm+"_coverage")==null || number(m,arm+"_coverage")<d.minCovariates()) blockers.add("COVARIATES");
        }
        long drift=seen.values().stream().filter(r->!first.get(r.user()).arm().equals(r.arm()))
                .map(Request::user).distinct().count();
        m.put("crossed_assigned_users",drift);
        if(drift>first.size()*d.maxContamination()) blockers.add("ASSIGNMENT_DRIFT");
        int units=first.size();
        double share=d.treatmentBps()/10000d;
        long assigned=first.values().stream().filter(r->second.equals(r.arm())).count();
        checkBalance(m,blockers,"assigned",share,units,assigned,d.srmAlpha());
        checkBalance(m,blockers,"visible",share,f.result().units().size(),(long)number(m,second+"_users"),d.srmAlpha());
        // 事前按两比例近似和已登记的聚类膨胀系数估算，实际区间仍使用用户聚类标准误。
        double a=d.baselineCtr(),b=a+d.mde();
        double z=AbStats.inverseNormalCdf(1-d.alpha()/2)+AbStats.inverseNormalCdf(d.power());
        double total=z*z*(a*(1-a)/(1-share)+b*(1-b)/share)*d.designEffect()/(d.mde()*d.mde());
        check(Double.isFinite(total) && total<Long.MAX_VALUE);
        long needBase=Math.max(d.minUsers(),(long)Math.ceil(total*(1-share)));
        long needTest=Math.max(d.minUsers(),(long)Math.ceil(total*share));
        m.put("required_baseline",needBase);
        m.put("required_treatment",needTest);
        if(number(m,"v1_users")<needBase || number(m,second+"_users")<needTest) blockers.add("POWER");
        if(!"MATURE".equals(m.get("window_state"))) {
            // 未成熟观测只保留排查分母、迟到和未决数，不能露出可被引用为结论的临时差值。
            m.keySet().removeIf(k->k.startsWith("raw_") || k.startsWith("cuped_") || k.endsWith("_adjusted")
                    || k.endsWith("_variance") || k.equals("theta") || k.equals("variance_reduction"));
        }
        if(m.get("raw_p")==null) blockers.add("UNDEFINED_INTERVAL");
        else if(aa && (number(m,"raw_p")<d.alpha() || number(m,"raw_lo")<=-d.aaMargin()
                || number(m,"raw_hi")>=d.aaMargin())) blockers.add("NOT_EQUIVALENT");
        m.put("blockers",String.join("|",blockers));
        m.remove("status");
        return new Readout(m,blockers);
    }

    private static void checkBalance(Map<String,Object> m,Set<String> blocks,String key,double share,
                                     int units,long assigned,double alpha) {
        Double actual=units>0?(double)assigned/units:null;
        Double p=units>0?AbStats.twoSidedPValue((assigned-share*units)/Math.sqrt(units*share*(1-share))):null;
        m.put(key+"_treatment_share",actual);
        m.put(key+"_srm_p",p);
        m.put(key+"_users",units);
        if(p==null || p<alpha) blocks.add("RATIO_MISMATCH");
    }

    private static Long p95(List<Long> values) {
        if(values.isEmpty()) return null;
        values.sort(Long::compareTo);
        return values.get((int)Math.ceil(values.size()*.95)-1);
    }

    private static <T> T load(Path file,String pin,Class<T> type,int limit) throws Exception {
        check(hash(pin) && Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS));
        try(var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] raw=in.readNBytes(limit+1);
            check(raw.length<=limit && digest(raw).equals(pin));
            return JSON.readValue(raw,type);
        }
    }

    /** 同一个冻结目录只签发一份不可改写的报告。不同版本使用新目录。 */
    private static void publish(Path root,byte[] report) throws IOException {
        var output=root.resolve("report.json");
        var temp=Files.createTempFile(root,".verified-",".tmp");
        try {
            Files.write(temp,report);
            try { Files.createLink(output,temp); }
            catch(FileAlreadyExistsException exists) {
                check(Files.isRegularFile(output,LinkOption.NOFOLLOW_LINKS) && Files.size(output)==report.length
                        && Arrays.equals(Files.readAllBytes(output),report));
            }
        } finally { Files.deleteIfExists(temp); }
    }

    private static boolean hash(String s) { return s!=null && s.matches("[a-f0-9]{64}"); }
    private static boolean token(String s) { return s!=null && s.matches("[a-zA-Z0-9_][a-zA-Z0-9_.:-]{0,127}"); }
    private static boolean rate(double v) { return v>=0 && v<=1; }
    private static double number(Map<String,Object> m,String key) { return ((Number)m.get(key)).doubleValue(); }
    private static void check(boolean result) {
        if(!result) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
