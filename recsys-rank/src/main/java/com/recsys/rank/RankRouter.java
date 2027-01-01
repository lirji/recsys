package com.recsys.rank;

import com.recsys.common.rank.RankService;
import com.recsys.common.rank.RankedItem;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 排序策略路由(@Primary,编排层注入的就是它)。
 *
 * <p>按 {@code recsys.rank.strategy} 选择实现,并实现优雅降级:
 * <ul>
 *   <li>strategy=onnx 且 LightGBM 模型就绪 → 走 {@link OnnxRankService};</li>
 *   <li>strategy=deepfm 且 DeepFM 模型就绪 → 走 {@link DeepFmRankService};</li>
 *   <li>strategy=dcn 且 DCN v2 模型就绪 → 走 {@link DcnRankService};</li>
 *   <li>否则(strategy=v1 / 模型未就绪 / 模型返回空)→ 回退 {@link RuleRankService}。</li>
 * </ul>
 * 隔离试点也可装配 ONNX，其余模型仅在对应 strategy 下存在(条件 Bean),故用 ObjectProvider 可选注入。
 *
 * <p>观测:每次排序打 {@code recsys.rank} 计数,tag {@code requested}(请求策略)/
 * {@code served}(实际执行)/{@code reason}。模型回退率 =
 * {@code recsys_rank_total{requested="onnx",served="rule"} / recsys_rank_total{requested="onnx"}}。
 * MeterRegistry 经 ObjectProvider 可选注入:在线由 rec-engine 提供;offline(eval 作业)无注册表时不打点。
 */
@Service
@Primary
public class RankRouter implements RankService {

    private static final Logger log = LoggerFactory.getLogger(RankRouter.class);

    private final RuleRankService rule;
    private final ObjectProvider<OnnxRankService> onnxProvider;
    private final ObjectProvider<DeepFmRankService> deepfmProvider;
    private final ObjectProvider<DcnRankService> dcnProvider;
    private final ObjectProvider<MmoeRankService> mmoeProvider;
    private final ObjectProvider<DinRankService> dinProvider;
    private final ObjectProvider<DienRankService> dienProvider;
    private final ObjectProvider<SimRankService> simProvider;
    private final ObjectProvider<PleRankService> pleProvider;
    private final ObjectProvider<MeterRegistry> meterRegistryProvider;
    private final RankProperties props;

    public RankRouter(RuleRankService rule,
                      ObjectProvider<OnnxRankService> onnxProvider,
                      ObjectProvider<DeepFmRankService> deepfmProvider,
                      ObjectProvider<DcnRankService> dcnProvider,
                      ObjectProvider<MmoeRankService> mmoeProvider,
                      ObjectProvider<DinRankService> dinProvider,
                      ObjectProvider<DienRankService> dienProvider,
                      ObjectProvider<SimRankService> simProvider,
                      ObjectProvider<PleRankService> pleProvider,
                      ObjectProvider<MeterRegistry> meterRegistryProvider,
                      RankProperties props) {
        this.rule = rule;
        this.onnxProvider = onnxProvider;
        this.deepfmProvider = deepfmProvider;
        this.dcnProvider = dcnProvider;
        this.mmoeProvider = mmoeProvider;
        this.dinProvider = dinProvider;
        this.dienProvider = dienProvider;
        this.simProvider = simProvider;
        this.pleProvider = pleProvider;
        this.meterRegistryProvider = meterRegistryProvider;
        this.props = props;
    }

    @Override
    public List<RankedItem> rank(long userId, List<Long> candidateItemIds, String scene) {
        return rank(userId, candidateItemIds, scene, null);
    }

    /**
     * 当前全局策略的模型是否就绪(E4 readiness 探针用)。v1/规则/未知策略无需模型 → 恒 true;
     * 模型策略(onnx/deepfm/dcn/mmoe/din/dien/ple)则看对应服务 isReady()。用于 k8s readiness:
     * 部署了模型策略但模型没加载 → readiness 不通过,不给它导流(避免全量退化为规则打分而无人察觉)。
     */
    public boolean activeStrategyReady() {
        String s = props.getStrategy() == null ? "v1" : props.getStrategy().toLowerCase();
        return switch (s) {
            case "onnx" -> { var x = onnxProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "deepfm" -> { var x = deepfmProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "dcn" -> { var x = dcnProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "mmoe" -> { var x = mmoeProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "din" -> { var x = dinProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "dien" -> { var x = dienProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "sim" -> { var x = simProvider.getIfAvailable(); yield x != null && x.isReady(); }
            case "ple" -> { var x = pleProvider.getIfAvailable(); yield x != null && x.isReady(); }
            default -> true;   // v1 / 规则 / 未知:无模型依赖,恒就绪
        };
    }

    /**
     * 带每请求策略覆盖的排序(供分层 A/B 的 rank 层使用)。
     *
     * @param strategyOverride 本次请求选用的策略(如 v1 / onnx);null/空 → 回落全局 {@code recsys.rank.strategy}
     */
    public List<RankedItem> rank(long userId, List<Long> candidateItemIds, String scene, String strategyOverride) {
        return rankWithEvidence(userId, candidateItemIds, scene, strategyOverride).items();
    }

    /** 请求级打分结果，不能从进程累计指标推断单次服务路径。 */
    public record Decision(List<RankedItem> items, String requested, String served, String reason, String artifact) {}

    /** 控制隔离试点双臂同时旁路缓存。 */
    public boolean evidenceEnabled() { return props.isEvidenceEnabled(); }

    /** 返回本次真实选择，回退也保留原请求臂。 */
    public Decision rankWithEvidence(long userId, List<Long> candidateItemIds, String scene, String strategyOverride) {
        var decision = decide(userId, candidateItemIds, scene, strategyOverride, true);
        MeterRegistry registry = meterRegistryProvider.getIfAvailable();
        if (registry != null) {
            registry.counter("recsys.rank", "requested", decision.requested(),
                    "served", decision.served(), "reason", decision.reason()).increment();
        }
        return decision;
    }

    /** 沿用普通排序策略和回退判定，试跑不计入实际服务次数，也不回填用户序列。 */
    public Decision preview(long userId, List<Long> candidateItemIds, String scene, String strategyOverride) {
        return decide(userId, candidateItemIds, scene, strategyOverride, false);
    }

    private Decision decide(long userId, List<Long> candidateItemIds, String scene, String strategyOverride,
                            boolean warmSequence) {
        String strategy = (strategyOverride == null || strategyOverride.isBlank())
                ? props.getStrategy() : strategyOverride;
        String requested = strategy == null ? "v1" : strategy.toLowerCase();

        if ("onnx".equals(requested)) {
            OnnxRankService onnx = onnxProvider.getIfAvailable();
            if (onnx == null || !onnx.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = onnx.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "onnx", "ok", onnx.artifact());
            }
            log.debug("ONNX 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("deepfm".equals(requested)) {
            DeepFmRankService deepfm = deepfmProvider.getIfAvailable();
            if (deepfm == null || !deepfm.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = deepfm.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "deepfm", "ok");
            }
            log.debug("DeepFM 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("dcn".equals(requested)) {
            DcnRankService dcn = dcnProvider.getIfAvailable();
            if (dcn == null || !dcn.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = dcn.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "dcn", "ok");
            }
            log.debug("DCN 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("mmoe".equals(requested)) {
            MmoeRankService mmoe = mmoeProvider.getIfAvailable();
            if (mmoe == null || !mmoe.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = mmoe.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "mmoe", "ok");
            }
            log.debug("MMoE 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("din".equals(requested)) {
            DinRankService din = dinProvider.getIfAvailable();
            if (din == null || !din.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = din.rank(userId, candidateItemIds, scene, warmSequence);
            if (!r.isEmpty()) {
                return served(r, requested, "din", "ok");
            }
            log.debug("DIN 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("dien".equals(requested)) {
            DienRankService dien = dienProvider.getIfAvailable();
            if (dien == null || !dien.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = dien.rank(userId, candidateItemIds, scene, warmSequence);
            if (!r.isEmpty()) {
                return served(r, requested, "dien", "ok");
            }
            log.debug("DIEN 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("sim".equals(requested)) {
            SimRankService sim = simProvider.getIfAvailable();
            if (sim == null || !sim.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = sim.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "sim", "ok");
            }
            log.debug("SIM 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        } else if ("ple".equals(requested)) {
            PleRankService ple = pleProvider.getIfAvailable();
            if (ple == null || !ple.isReady()) {
                return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "not_ready");
            }
            List<RankedItem> r = ple.rank(userId, candidateItemIds, scene);
            if (!r.isEmpty()) {
                return served(r, requested, "ple", "ok");
            }
            log.debug("PLE 返回空,回退规则排序 user={}", userId);
            return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "empty");
        }
        // 请求即规则排序(v1 / 未知策略):served=rule 但不是回退,reason=ok
        return served(rule.rank(userId, candidateItemIds, scene), requested, "rule", "ok");
    }

    private Decision served(List<RankedItem> result, String requested, String served, String reason) {
        return served(result, requested, served, reason, "rule".equals(served) ? props.getEvidenceBuild() : null);
    }

    private Decision served(List<RankedItem> result, String requested, String served, String reason, String artifact) {
        return new Decision(result, requested, served, reason, artifact);
    }
}
