package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.offline.AbStats.CupedObservation;
import com.recsys.offline.AbStats.CupedSummary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.stereotype.Component;

import java.nio.file.*;
import java.util.*;

/** V22 隔离重算。输入为受控单范围快照，只有汇总可以输出，始终禁止得出正式收益结论。 */
@Component
public class AbEvidenceJob implements OfflineJob {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    @Autowired(required = false)
    private ExperimentReportBinding binding;

    /** 所有时间使用 UTC 毫秒，点击窗口左闭右开，水位为已完整消费的上界。 */
    record Plan(String scope, String source, String scene, String version, String build, String modelSha,
                long start, long end, int preDays, long horizon, long watermark, boolean holesClosed,
                int sourceAccepted, int minUsers, double alpha, double power, double mde,
                double maxFallback, double maxContamination) {}
    record Exposure(String id, String user, String item, long at, String traffic, boolean accepted,
                    String arm, String version, String requested, String served, String reason, String artifact) {}
    record Click(String id, String exposure, String user, String item, long at, String traffic,
                 boolean verified, String arm) {}
    record Input(Plan plan, List<Exposure> exposures, List<Click> clicks) {}
    record Unit(String arm, int exposures, int clicks, Double preCtr, boolean crossed) {}
    record Result(Map<String, Unit> units, Map<String, Object> metrics,
                  Map<String, Exposure> eligible, Map<String,Long> firstClick) {
        Set<String> clicked() { return firstClick.keySet(); }
    }

    @Override public String name() { return "ab-evidence"; }

    /** 摘要由调用方事先固定。绑定启用时复用 B3 的不可覆盖暂存和版本片段。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        generate(args,Path.of("eval"));
    }

    void generate(ApplicationArguments args, Path dir) throws Exception {
        if (args.containsOption("observations") || args.containsOption("observations-sha256")) {
            require(!args.containsOption("snapshot") && !args.containsOption("sha256"));
            var frozen = FrozenFeedback.read(args);
            render(dir, frozen.plan(), frozen.hash(), frozen.result());
            return;
        }
        Path file = Path.of(option(args, "snapshot"));
        byte[] bytes;
        try (var stream = Files.newInputStream(file)) { bytes = stream.readNBytes(MAX_BYTES + 1); }
        String hash = ExperimentReportBinding.digest(bytes);
        require(bytes.length <= MAX_BYTES && hash.equals(option(args, "sha256")));
        Input input = JSON.readValue(bytes, Input.class);
        render(dir, input.plan, hash, calculate(input));
    }

    private void render(Path dir, Plan plan, String hash, Result result) throws Exception {
        // 兼容既有五列观测报表。禁止填充旧 Wilson/显著性字段，以免误读为收益结论。
        var metrics = result.metrics;
        var csv = new StringBuilder("bucket,impressions,clicks,ctr,users,input_sha256,")
                .append(String.join(",", metrics.keySet())).append('\n');
        for (var arm : List.of("v1","onnx")) {
            csv.append(arm);
            for (var key : List.of("_exposures","_clicks","_ctr","_users"))
                csv.append(',').append(Objects.toString(metrics.get(arm+key),""));
            csv.append(',').append(hash);
            metrics.values().forEach(v -> csv.append(',').append(Objects.toString(v,"")));
            csv.append('\n');
        }
        if (binding != null) {
            binding.generateEvidence(dir, plan, (a,b,tmp) -> Files.writeString(tmp,csv));
        } else {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, ".evidence-", ".partial");
            try {
                Files.writeString(tmp,csv);
                Files.createLink(dir.resolve("ab-evidence-" + UUID.randomUUID() + ".csv"),tmp);
            } finally { Files.deleteIfExists(tmp); }
        }
    }

    private static String option(ApplicationArguments args, String key) {
        var values = args.getOptionValues(key);
        require(values != null && values.size() == 1);
        return values.getFirst();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("实验快照输入、摘要或同号身份冲突");
    }

    private static boolean token(String s) { return s != null && s.matches("[a-zA-Z0-9_][a-zA-Z0-9_.:-]{0,127}"); }
    private static boolean rate(double d) { return d >= 0 && d <= 1; }
    private static void count(Map<String,Object> m,String key) { m.merge(key,1,(a,b) -> (int)a + (int)b); }
    private static Double ratio(double n,double d) { return d == 0 ? null : n / d; }

    /** 同号内容冲突中断重算，完全一致的恢复副本才可去重。 */
    static Result calculate(Input input) {
        return calculate(input, false);
    }

    /** 验证过来源与可见资格的冻结数据才允许使用新的可见口径。 */
    static Result calculate(Input input, boolean visible) {
        return calculate(input, visible, false);
    }

    /** A/A 的第二组单独编码，要求两个组都实际使用相同的基线，不能把它计入模型命中。 */
    static Result calculate(Input input, boolean visible, boolean placebo) {
        String second=placebo?"placebo":"onnx";
        Plan p = input.plan;
        require((visible ? Set.of("VERIFIED_VISIBLE", "SANDBOX") : Set.of("SYNTHETIC","SANDBOX","LEGACY_DELIVERY")).contains(p.source)
                && token(p.scope) && token(p.scene) && token(p.version) && token(p.build)
                && p.modelSha.matches("[0-9a-f]{64}") && p.preDays > 0 && p.preDays <= 365
                && p.start >= p.preDays * 86400000L && p.end > p.start && p.watermark >= 0
                && p.horizon > 0 && p.end <= Long.MAX_VALUE - p.horizon && p.minUsers >= 2
                && p.alpha > 0 && p.alpha < 1 && p.power > 0 && p.power < 1 && p.mde > 0 && p.mde < 1
                && rate(p.maxFallback) && rate(p.maxContamination) && p.sourceAccepted >= 0);
        var m = new TreeMap<String,Object>();
        JSON.convertValue(p, new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {}).forEach(m::put);
        m.put("status","DIAGNOSTIC_ONLY");
        m.put("method","USER_ITT_RATIO_CLUSTER_Z");
        m.put("baseline","v1");
        m.put("treatment",second);
        var blocked = new TreeSet<String>();
        if (!p.holesClosed) blocked.add("SOURCE_GAPS");
        if (p.watermark < p.end) blocked.add("IMMATURE");
        var seen = new HashMap<String,Exposure>();
        var eligible = new HashMap<String,Exposure>();
        var byUser = new TreeMap<String,List<Exposure>>();
        int requested = 0, fallback = 0, missing = 0, post = 0;
        for (Exposure e : input.exposures) {
            require(token(e.id) && token(e.user) && token(e.item));
            Exposure old = seen.putIfAbsent(e.id,e);
            if (old != null) { require(old.equals(e)); count(m,"duplicate_exposure"); continue; }
            if (!p.source.equals(e.traffic)) { count(m,"excluded_traffic"); continue; }
            if (!e.accepted) { count(m,"rejected_exposure"); continue; }
            if (e.at < p.start - p.preDays * 86400000L || e.at >= p.end) { count(m,"outside_window"); continue; }
            if (e.at >= p.watermark) { count(m,"late_exposure"); continue; }
            if (e.at < p.start) {
                // 预实验点击必须在实验开始前已完整成熟。
                if (e.at + p.horizon > p.start) { count(m,"pre_overlap"); continue; }
            } else {
                if (!"v1".equals(e.arm) && !second.equals(e.arm)) { count(m,"invalid_arm"); continue; }
                post++;
                if (e.at + p.horizon > p.watermark) blocked.add("IMMATURE");
                boolean onnx = "onnx".equals(e.arm);
                boolean rule = "rule".equals(e.served) && p.build.equals(e.artifact);
                boolean fellBack = onnx && rule && ("not_ready".equals(e.reason) || "empty".equals(e.reason));
                boolean served = "ok".equals(e.reason) && (onnx
                        ? "onnx".equals(e.served) && p.modelSha.equals(e.artifact) : rule);
                if (!p.version.equals(e.version) || !(placebo?"v1":e.arm).equals(e.requested) || !(served || fellBack)) missing++;
                else if (onnx) { requested++; if (fellBack) fallback++; }
            }
            eligible.put(e.id,e);
            byUser.computeIfAbsent(e.user,k -> new ArrayList<>()).add(e);
        }
        var events = new HashMap<String,Click>();
        var firstClick = new HashMap<String,Long>();
        for (Click c : input.clicks) {
            require(token(c.id));
            Click old = events.putIfAbsent(c.id,c);
            if (old != null) { require(old.equals(c)); count(m,"duplicate_click_event"); continue; }
            Exposure e = eligible.get(c.exposure);
            if (!p.source.equals(c.traffic)) count(m,"excluded_click_traffic");
            else if (!c.verified) count(m,"unverified");
            else if (e == null) count(m,"unmatched");
            else if (!e.user.equals(c.user) || !e.item.equals(c.item)) count(m,"wrong_subject_or_item");
            else if (!Objects.equals(e.arm,c.arm)) count(m,"wrong_arm");
            else if (c.at >= p.watermark) count(m,"late_click");
            else if (c.at < e.at || c.at >= e.at + p.horizon) count(m,"outside_horizon");
            else {
                // 多个可验证点击只计一个标签，播放和收藏的下界取实际最早的点击时间。
                if(firstClick.containsKey(e.id)) count(m,"repeat_click");
                firstClick.merge(e.id,c.at,Math::min);
            }
        }

        var units = new TreeMap<String,Unit>();
        for (var entry : byUser.entrySet()) {
            var rows = entry.getValue();
            rows.sort(Comparator.comparingLong(Exposure::at).thenComparing(Exposure::id));
            int n = 0, y = 0, pre = 0, preY = 0;
            String arm = null;
            boolean crossed = false;
            for (Exposure e : rows) {
                int hit = firstClick.containsKey(e.id) ? 1 : 0;
                if (e.at < p.start) { pre++; preY += hit; continue; }
                if (arm == null) arm = e.arm;
                crossed |= !arm.equals(e.arm);
                n++; y += hit;
            }
            if (n > 0) units.put(entry.getKey(),new Unit(arm,n,y,ratio(preY,pre),crossed));
        }
        long crossed = units.values().stream().filter(Unit::crossed).count();
        m.put("source_rows",input.exposures.size());
        m.put("click_rows",input.clicks.size());
        m.put("consumed_unique_clicks",events.size());
        m.put("consumed_unique",seen.size()); m.put("eligible_post",post);
        m.put("auditable_onnx",requested); m.put("fallback",fallback); m.put("fallback_rate",ratio(fallback,requested));
        m.put("missing_evidence",missing); m.put("missing_rate",ratio(missing,post));
        m.put("crossed_users",crossed); m.put("contamination",ratio(crossed,units.size()));
        if (missing > 0) blocked.add("MISSING_EVIDENCE");
        if (post != p.sourceAccepted) blocked.add("COUNT_MISMATCH");
        if (fallback > p.maxFallback * requested) blocked.add("FALLBACK");
        if (crossed > p.maxContamination * units.size()) blocked.add("CONTAMINATION");

        var base = observations(units,"v1");
        var test = observations(units,second);
        if (base.isEmpty()) blocked.add("NO_BASELINE");
        if (Math.min(base.size(),test.size()) < p.minUsers) blocked.add("LOW_SAMPLE");
        var all = new ArrayList<>(base);
        all.addAll(test);
        var model = AbStats.fitCuped(all);
        m.put("theta",model.applied() ? model.theta() : null);
        m.put("variance_reduction",model.applied() ? model.varianceReduction() : null);
        if (!model.applied()) blocked.add("NO_CUPED");
        var b = AbStats.summarizeCuped(base,model);
        var t = AbStats.summarizeCuped(test,model);
        arm(m,"v1",b); arm(m,second,t);
        compare(m,"raw",b,t,false,p.alpha);
        if (model.applied()) compare(m,"cuped",b,t,true,p.alpha);
        m.put("blockers",String.join("|",blocked));
        return new Result(units, m, Map.copyOf(eligible), Map.copyOf(firstClick));
    }

    private static List<CupedObservation> observations(Map<String,Unit> users,String arm) {
        return users.values().stream().filter(u -> arm.equals(u.arm))
                .map(u -> new CupedObservation(u.clicks,u.exposures,u.preCtr)).toList();
    }

    private static void arm(Map<String,Object> m,String key,CupedSummary s) {
        m.put(key+"_users",s.units()); m.put(key+"_exposures",(long)s.totalDenominator());
        m.put(key+"_clicks",(long)s.totalNumerator()); m.put(key+"_ctr",s.units()==0 ? null : s.rawMean());
        m.put(key+"_coverage",ratio(s.covariateUnits(),s.units()));
        m.put(key+"_raw_variance",s.units()<2 ? null : s.rawStandardError()*s.rawStandardError());
        m.put(key+"_cuped_variance",s.units()<2 || m.get("theta")==null
                ? null : s.standardError()*s.standardError());
        m.put(key+"_adjusted",s.units()==0 || m.get("theta")==null ? null : s.adjustedMean());
    }

    /** 按用户聚类标准误估计两组均值差，零方差或人数不足不输出虚假显著性。 */
    private static void compare(Map<String,Object> m,String key,CupedSummary b,CupedSummary t,boolean adjusted,double alpha) {
        if (Math.min(b.units(),t.units()) == 0) return;
        double base = adjusted ? b.adjustedMean() : b.rawMean();
        double diff = (adjusted ? t.adjustedMean() : t.rawMean()) - base;
        m.put(key+"_diff",diff); m.put(key+"_lift",ratio(diff,base));
        if (Math.min(b.units(),t.units()) < 2) return;
        double se = adjusted ? Math.hypot(b.standardError(),t.standardError())
                : Math.hypot(b.rawStandardError(),t.rawStandardError());
        m.put(key+"_variance",se * se);
        if (se <= 0) return;
        double margin = AbStats.inverseNormalCdf(1 - alpha / 2) * se;
        m.put(key+"_lo",diff-margin); m.put(key+"_hi",diff+margin);
        m.put(key+"_p",AbStats.twoSidedPValue(diff / se));
    }
}
