package com.recsys.recengine.experiment;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 分层实验分桶服务:对每层用 {@code hash(userId|salt) % 100} 落桶,按权重命中 variant。
 *
 * <p>**确定性**:同一 userId 在同一层永远命中同一 variant(分桶只依赖 userId 和 salt),
 * 版本模式先冻结加载结果，再按配置版本隔离结果缓存。
 */
@Service
@EnableConfigurationProperties(ExperimentProperties.class)
public class ExperimentService {

    private static final int BUCKETS = 100;

    private final ExperimentProperties props;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ExperimentAuthority authority;
    private ExperimentAuthority.Loaded fixed;

    /** 在发起计算前冻结一个版本，广告、自然分桶与缓存使用同一个引用。 */
    public ExperimentService freeze(String version) {
        if (authority == null) {
            if (version != null) throw new IllegalStateException("待恢复交付依赖实验版本");
            return this;
        }
        var pinned = version==null ? authority.loaded() : authority.loadVersion(version);
        var service = new ExperimentService(pinned.payload().base, override);
        service.fixed = pinned;
        return service;
    }

    /** 返回交付与缓存所绑定的版本，兼容模式为空。 */
    public String pinnedVersion() { return fixed == null ? null : fixed.version(); }

    private final ExperimentOverrideService override;   // P3:Redis 动态覆盖(放量/开关,不重启)

    public ExperimentService(ExperimentProperties props, ExperimentOverrideService override) {
        this.props = props;
        this.override = override;
    }

    /** 为该用户在所有已配置的层上做分桶,返回各层命中的 variant。 */
    public ExperimentDecision assign(long userId, String scene) {
        if (authority != null) return freeze(null).assign(userId,scene);
        ExperimentDecision decision = new ExperimentDecision();
        for (var entry : props.getLayers().entrySet()) {
            String layer = entry.getKey();
            if (ExperimentDecision.LAYER_AD.equals(layer)) {
                continue;   // 广告层由广告链路单独分桶(见 adVariant),不混入推荐 bucketTag
            }
            ExperimentProperties.Layer cfg = entry.getValue();
            List<ExperimentProperties.Variant> variants = cfg.getVariants();
            if (variants == null || variants.isEmpty()) {
                continue;
            }
            ExperimentProperties.Variant chosen = pick(userId, layer, cfg, variants);
            decision.put(layer, chosen.getName(), fixed==null ? chosen.getParams() : safeParams(chosen));
        }
        return decision;
    }

    /**
     * 广告分层 A/B(docs/05):为用户在 {@code ad} 层确定性分桶,返回命中变体(name + params,
     * 如 {@code reserve-price})。未配置 {@code ad} 层或无变体 → 返回 null(广告链路用全局默认)。
     */
    public ExperimentProperties.Variant adVariant(long userId) {
        if (authority != null) return freeze(null).adVariant(userId);
        ExperimentProperties.Layer cfg = props.getLayers().get(ExperimentDecision.LAYER_AD);
        if (cfg == null || cfg.getVariants() == null || cfg.getVariants().isEmpty()) {
            return null;
        }
        var chosen=pick(userId, ExperimentDecision.LAYER_AD, cfg, cfg.getVariants());
        if(fixed==null) return chosen;
        // 广告调用方持有可变的配置类型，不能将共享快照中的对象直接交出。
        var result=new ExperimentProperties.Variant();
        result.setWeight(chosen.getWeight());
        result.setName(chosen.getName());
        result.setParams(safeParams(chosen));
        return result;
    }

    private static Map<String,String> safeParams(ExperimentProperties.Variant v) {
        return v.getParams()==null ? Map.of() : java.util.Collections.unmodifiableMap(v.getParams());
    }

    private ExperimentProperties.Variant pick(long userId, String layer,
                                              ExperimentProperties.Layer cfg,
                                              List<ExperimentProperties.Variant> variants) {
        // 全局开关:Redis 覆盖优先,否则静态。关闭 → 固定第一个 variant 作基线
        Boolean gEnabled = fixed==null ? override.globalEnabled() : (Boolean)fixed.payload().overrides.get("enabled");
        boolean enabled = gEnabled != null ? gEnabled : props.isEnabled();
        // 层开关:Redis 覆盖该层 off → 该层也退基线(实现"停某层实验"不重启)
        Boolean lEnabled = fixed==null ? override.layerEnabled(layer) : (Boolean)fixed.payload().overrides.get(layer+".enabled");
        if (!enabled || Boolean.FALSE.equals(lEnabled)) {
            return variants.get(0);
        }
        // 变体权重:Redis 覆盖优先(放量/停止),否则静态 weight
        int totalWeight = 0;
        int[] w = new int[variants.size()];
        for (int i = 0; i < variants.size(); i++) {
            Integer ov = fixed==null ? override.variantWeight(layer, variants.get(i).getName())
                    : (Integer)fixed.payload().overrides.get(layer+"."+variants.get(i).getName()+".weight");
            w[i] = Math.max(0, ov != null ? ov : variants.get(i).getWeight());
            totalWeight += w[i];
        }
        if (totalWeight <= 0) {
            return variants.get(0);
        }
        int bucket = Math.floorMod((userId + "|" + cfg.getSalt()).hashCode(), BUCKETS);
        int threshold = bucket * totalWeight; // bucket*total < cum*100 等价 bucket/100 < cum/total
        int cum = 0;
        for (int i = 0; i < variants.size(); i++) {
            cum += w[i];
            if (threshold < cum * BUCKETS) {
                return variants.get(i);
            }
        }
        return variants.get(variants.size() - 1);
    }

    /** 空判定(无任何分层),用于实验配置缺失时。 */
    public ExperimentDecision empty() {
        return new ExperimentDecision();
    }

    Map<String, ExperimentProperties.Layer> layers() {
        return props.getLayers();
    }
}
