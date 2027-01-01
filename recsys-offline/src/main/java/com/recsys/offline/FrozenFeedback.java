package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.bandit.BanditModelDto;
import com.recsys.common.bandit.LinUcbModel;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.AbEvidenceJob.*;
import com.recsys.rank.FeatureAssembler;
import org.springframework.boot.ApplicationArguments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

/** 冻结可见回执与点击的单一归因结果。只输出汇总或充分统计，不写原始主体、资格和特征。 */
final class FrozenFeedback {
    private static final int LIMIT = 32 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);

    /** at 是可信可见时间。实际展示前的特征时间必须不晚于交付时间。 */
    record Visible(String scope, String scene, String policy, long issued, long expires,
                   boolean qualified, Exposure fact) {}
    record Action(String scope, String scene, String policy, String version, String action, Click fact) {}
    record Context(String exposure, long available, List<Double> dense) {}
    record Snapshot(int schemaVersion, String dataset, String approvalRef, String policy, Plan plan,
                    List<Visible> visible, List<Action> actions, List<String> order, List<Context> contexts) {}
    record Model(String input, String digest, long rows, String payload) {}

    private final Snapshot snapshot;
    private final String hash;
    private final Result result;
    private final Map<String, Visible> receipts;
    private final boolean mature;

    Plan plan() { return snapshot.plan; }
    String hash() { return hash; }
    Result result() { return result; }

    /** 外部摘要锁定实际读取字节。正式输入还需由作业环境独立绑定获准摘要，文件自报来源不能升级权限。 */
    static FrozenFeedback read(ApplicationArguments args) {
        return read(args, System.getenv("RECSYS_VERIFIED_OBSERVATIONS_SHA256"));
    }

    static FrozenFeedback read(ApplicationArguments args, String authorized) {
        return read(args,authorized,false);
    }

    static FrozenFeedback read(ApplicationArguments args,String authorized,boolean placebo) {
        return read(args, authorized, placebo, receipt -> true);
    }

    /** 有独立请求账本时，先核对观察窗内回执的签发归属，再归因点击。 */
    static FrozenFeedback read(ApplicationArguments args,String authorized,boolean placebo,java.util.function.Predicate<Visible> bound) {
        String location = JobArguments.text(args, "observations", "");
        String pin = JobArguments.text(args, "observations-sha256", "");
        require(pin.matches("[a-f0-9]{64}"));
        Path file = Path.of(location);
        require(file.isAbsolute() && file.normalize().equals(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(LIMIT + 1);
            require(bytes.length <= LIMIT && pin.equals(ExperimentReportBinding.digest(bytes)));
            Snapshot s = JSON.readValue(bytes, Snapshot.class);
            require(s != null && s.schemaVersion == 1 && s.plan != null && s.dataset != null
                    && s.dataset.matches("[0-9a-f]{64}") && token(s.policy) && token(s.approvalRef)
                    && s.visible != null && s.actions != null && s.order != null && s.contexts != null);
            require("SANDBOX".equals(s.plan.source())
                    || "VERIFIED_VISIBLE".equals(s.plan.source()) && pin.equals(authorized));
            return new FrozenFeedback(s, pin, placebo, bound);
        } catch (IOException | IllegalArgumentException | NullPointerException invalid) {
            // 外部输入异常可能包含片段，不把原始字节或主体信息带入运行日志。
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        }
    }

    String dataset() { return snapshot.dataset; }
    String policy() { return snapshot.policy; }
    long issued(String exposure) { return receipts.get(exposure).issued(); }

    private FrozenFeedback(Snapshot s, String digest,boolean placebo,java.util.function.Predicate<Visible> bound) {
        snapshot = s;
        hash = digest;
        var p = s.plan;
        receipts = new TreeMap<>();
        int duplicates = 0;
        for (Visible v : s.visible) {
            require(v != null && v.fact != null && p.scope().equals(v.scope) && p.scene().equals(v.scene)
                    && s.policy.equals(v.policy) && p.version().equals(v.fact.version())
                    && p.source().equals(v.fact.traffic()) && v.issued >= 0 && v.expires > v.issued);
            if (v.qualified && v.fact.accepted()) require(v.issued <= v.fact.at() && v.fact.at() < v.expires);
            Visible prior = receipts.putIfAbsent(v.fact.id(), v);
            if (prior != null) { require(prior.equals(v)); duplicates++; }
        }
        var qualified = new ArrayList<Exposure>();
        int unqualified = 0, unbound = 0;
        for (var receipt : receipts.values()) {
            var fact = receipt.fact();
            if (!receipt.qualified) unqualified++;
            else if (fact.accepted() && fact.at() >= p.start() && fact.at() < p.end() && !bound.test(receipt)) unbound++;
            else qualified.add(fact);
        }
        var events = new HashMap<String, Action>();
        var clicks = new ArrayList<Click>();
        int other = 0, repeated = 0, invalidClicks = 0;
        for (var action : s.actions) {
            require(action != null && action.fact != null && token(action.fact.id()) && token(action.action));
            var prior = events.putIfAbsent(action.fact.id(), action);
            if (prior != null) { require(prior.equals(action)); repeated++; continue; }
            if (!p.scope().equals(action.scope) || !p.scene().equals(action.scene) || !s.policy.equals(action.policy)
                    || !p.version().equals(action.version) || !"CLICK".equals(action.action)) {
                other++;
                if ("CLICK".equals(action.action)) invalidClicks++;
                continue;
            }
            clicks.add(action.fact);
        }
        result = AbEvidenceJob.calculate(new Input(p, qualified, clicks), true, placebo);
        var m = result.metrics();
        long visible = result.eligible().values().stream().filter(e -> e.at() >= p.start()).count();
        long hits = result.clicked().stream().filter(id -> result.eligible().get(id).at() >= p.start()).count();
        mature = unbound == 0 && p.holesClosed() && p.watermark() >= p.end() + p.horizon() && visible == p.sourceAccepted();
        m.put("basis", p.source().equals("SANDBOX") ? "SANDBOX_VISIBLE" : "VERIFIED_VISIBLE");
        m.put("policy_version", s.policy);
        m.put("receipt_replays", duplicates);
        m.put("unqualified", unqualified);
        if (unbound > 0) m.put("unbound_receipts", unbound);
        m.put("action_replays", repeated);
        m.put("excluded_actions", other);
        if(invalidClicks>0) m.put("foreign_clicks",invalidClicks);
        m.put("unique_visible", visible);
        m.put("unique_clicked", hits);
        m.put("visible_ctr", !mature || visible == 0 ? null : (double) hits / visible);
        m.put("window_state", !mature ? "INCOMPLETE" : visible == 0 ? "NO_DATA" : "MATURE");
        if (!mature) {
            // 旧五列表格只认分臂 CTR，也不得把延迟水位下的临时值展示成完整统计。
            for (String arm : List.of("v1", placebo?"placebo":"onnx")) m.put(arm + "_ctr", null);
            String blocked = m.get("blockers").toString();
            m.put("blockers", (blocked.isEmpty() ? "" : blocked + "|") + "INCOMPLETE_WINDOW");
        }
    }

    /** 按被重复的曝光归属计数，点击重放按曝光时间分区。 */
    void countSampleReplays(FeedbackSampleManifest manifest) {
        var ids = new HashSet<String>();
        for (var v : snapshot.visible) {
            if (!ids.add(v.fact.id())) manifest.counts(v.fact.at()).duplicates++;
        }
        ids.clear();
        for (var a : snapshot.actions) {
            require(Set.of("IMPRESSION", "CLICK", "LIKE", "RATING", "PLAY").contains(a.action));
            if (!ids.add(a.fact.id())) {
                var v = receipts.get(a.fact.exposure());
                manifest.counts(v == null ? a.fact.at() : v.fact.at()).duplicates++;
            }
        }
    }

    record TrainingRow(Exposure fact,long issued,List<Double> dense,Long firstClick) {}

    /** 统一接收已成熟、带决策时特征的可见样本。所有下游的点击标签必须等于同一归因结果。 */
    List<TrainingRow> trainingRows(String scope,String dataset,long cutoff) {
        return trainingRowsMs(scope, dataset, Math.multiplyExact(cutoff, 1000L));
    }

    /** 清单截点精确到毫秒，避免整秒截断拒绝已成熟窗口。 */
    List<TrainingRow> trainingRowsMs(String scope, String dataset, long cutoffMs) {
        var p = plan();
        require(mature && p.scope().equals(scope) && snapshot.dataset.equals(dataset)
                && p.watermark() <= cutoffMs
                && FeatureAssembler.FEATURE_ORDER.equals(snapshot.order)
                && Integer.valueOf(0).equals(result.metrics().get("missing_evidence")));
        var contexts = new TreeMap<String, Context>();
        for (Context row : snapshot.contexts) {
            require(row != null && token(row.exposure) && row.dense != null && row.dense.size() == snapshot.order.size()
                    && row.dense.stream().allMatch(n -> n != null && Double.isFinite(n) && n >= 0 && n <= 1)
                    && contexts.putIfAbsent(row.exposure, row) == null);
        }
        var rows=new ArrayList<TrainingRow>();
        for (var entry : receipts.entrySet()) {
            var exposure = result.eligible().get(entry.getKey());
            if (exposure == null || exposure.at() < p.start()) continue;
            var context = contexts.remove(exposure.id());
            require(context != null && context.available >= 0 && context.available <= entry.getValue().issued);
            rows.add(new TrainingRow(exposure,entry.getValue().issued,List.copyOf(context.dense),result.firstClick().get(exposure.id())));
        }
        require(contexts.isEmpty());
        return List.copyOf(rows);
    }

    /** 只使用每次交付当时的五维特征，绝不根据当前用户或物品状态回填历史。 */
    Model bandit(String scope, String dataset, long cutoff) throws IOException {
        var model = LinUcbModel.create(snapshot.order.size(), 1);
        long positive = 0;
        for(TrainingRow row:trainingRows(scope,dataset,cutoff)) {
            int reward = row.firstClick()!=null ? 1 : 0;
            model.accumulate(row.dense.stream().mapToDouble(Double::doubleValue).toArray(), reward);
            positive += reward;
        }
        require(positive > 0 && positive < model.getN());
        var payload = JSON.writeValueAsString(BanditModelDto.from(snapshot.order, model));
        return new Model(hash, ExperimentReportBinding.digest(payload.getBytes(StandardCharsets.UTF_8)), model.getN(), payload);
    }

    private static boolean token(String s) { return s != null && s.matches("[a-zA-Z0-9_][a-zA-Z0-9_.:-]{0,127}"); }
    private static void require(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
