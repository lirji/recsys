package com.recsys.rank;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.recsys.common.feature.FeatureService;
import com.recsys.common.rank.RankService;
import com.recsys.common.rank.RankedItem;
import com.recsys.content.ContentService;
import com.recsys.content.Item;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * v3 ONNX 排序(Track C3 / Track D 产出消费方)。
 *
 * <p>加载离线 LightGBM 训练并导出的 {@code model.onnx},用共享 {@link FeatureAssembler}
 * 装配候选特征(与训练侧 gen-samples 完全一致),onnxruntime 批量预测 CTR 后降序。
 *
 * <p>当 {@code recsys.rank.strategy=onnx}、配置独立模型包或开启隔离打分证据时创建。模型加载失败则 {@link #isReady()} 为 false,
 * 由 {@link RankRouter} 回退规则排序(架构要求:模型加载失败回退规则打分,绝不让请求挂掉)。
 */
@Service
@org.springframework.context.annotation.Conditional(OnnxRankService.LoadCondition.class)
@EnableConfigurationProperties(RankProperties.class)
public class OnnxRankService implements RankService {

    private static final Logger log = LoggerFactory.getLogger(OnnxRankService.class);

    private final FeatureService featureService;
    private final ContentService contentService;
    private final RankProperties props;

    private OrtEnvironment env;
    /** 规则为全局默认策略时，试点仍可给 ONNX 分桶独立打分。 */
    static final class LoadCondition extends org.springframework.boot.autoconfigure.condition.AnyNestedCondition {
        LoadCondition() { super(ConfigurationPhase.PARSE_CONFIGURATION); }
        @ConditionalOnProperty(name = "recsys.rank.strategy", havingValue = "onnx")
        static class Global {}
        @ConditionalOnProperty(name = "recsys.rank.evidence-enabled", havingValue = "true")
        static class Pilot {}
        @ConditionalOnProperty(name = "recsys.rank.onnx-bundle-dir")
        static class Mounted {}
    }

    /** 仅暴露已装载的逻辑引用，不返回文件、探针用户或本地路径。 */
    public record Identity(String artifact, String manifest, String scope, String dataset, String feature,
                           String vector, String probe) {}
    private volatile Identity identity;
    public Identity identity() { return ready ? identity : null; }
    private String artifact;
    String artifact() { return artifact; }

    private OrtSession session;
    private String inputName;
    private java.util.Set<String> scoreOutput;
    private volatile boolean ready = false;

    public OnnxRankService(FeatureService featureService, ContentService contentService,
                           RankProperties props) {
        this.featureService = featureService;
        this.contentService = contentService;
        this.props = props;
    }

    @PostConstruct
    void load() {
        try {
            boolean mounted = props.getOnnxBundleDir() != null || props.getOnnxBundleSha256() != null;
            String manifest = props.getOnnxBundleSha256();
            var bundle = mounted ? ServingBundle.verified(props.getOnnxBundleDir(), manifest) : null;
            byte[] model = bundle != null ? bundle.model() : readModel(props.getOnnxModelPath());
            env = OrtEnvironment.getEnvironment();
            try (var options = new OrtSession.SessionOptions()) {
                session = env.createSession(model, options);
            }
            if (session.getNumInputs() != 1) {
                throw new IllegalArgumentException("排序模型只允许一个输入");
            }
            inputName = session.getInputNames().iterator().next();
            var info = (ai.onnxruntime.TensorInfo) session.getInputInfo().get(inputName).getInfo();
            long[] shape = info.getShape();
            if ((mounted && !"input".equals(inputName)) || shape.length != 2
                    || shape[0] >= 0 || shape[1] != FeatureAssembler.dim()) {
                throw new IllegalArgumentException("排序模型输入契约不一致");
            }
            // LightGBM 另有整型标签输出，旧导出器把其批次误标为一。只取有语义的概率张量。
            var outputs = session.getOutputInfo();
            var floats = outputs.entrySet().stream().filter(e -> e.getValue().getInfo() instanceof ai.onnxruntime.TensorInfo t
                    && t.type == ai.onnxruntime.OnnxJavaType.FLOAT).map(Map.Entry::getKey).toList();
            if (!floats.contains("probabilities") && floats.size()!=1) {
                throw new IllegalArgumentException("排序概率输出不唯一");
            }
            scoreOutput = java.util.Set.of(floats.contains("probabilities") ? "probabilities" : floats.getFirst());
            // 实际执行动态批次，避免把仅能创建会话的模型标记为可用。
            predict(new float[2][FeatureAssembler.dim()]);
            artifact = ServingBundle.digest(model);
            if (bundle != null) identity = new Identity(artifact, manifest, bundle.scope(),
                    bundle.dataset(), bundle.feature(), bundle.vector(), bundle.probe());
            ready = true;
            log.info("ONNX 排序模型加载成功，版本={}", artifact);
        } catch (Exception | LinkageError e) {
            close();
            log.warn("ONNX 排序模型不可用，将回退规则排序，类型={}", e.getClass().getSimpleName());
        }
    }

    public boolean isReady() {
        return ready;
    }

    @Override
    public List<RankedItem> rank(long userId, List<Long> candidateItemIds, String scene) {
        if (!ready || candidateItemIds == null || candidateItemIds.isEmpty()) {
            return List.of();
        }
        try {
            Map<Long, Item> items = contentService.findByIds(candidateItemIds);
            Map<String, Double> userFeat = featureService.userFeatures(userId);
            // 批量预取候选特征(一次 pipeline),消除候选循环里逐个 HGETALL 的 N+1
            Map<Long, Map<String, Double>> itemFeats = featureService.itemFeatures(candidateItemIds);

            int n = candidateItemIds.size();
            int dim = FeatureAssembler.dim();
            float[][] x = new float[n][dim];
            double[][] raw = new double[n][];
            for (int i = 0; i < n; i++) {
                long itemId = candidateItemIds.get(i);
                Item it = items.get(itemId);
                String cat = it == null ? null : it.category();
                double[] f = FeatureAssembler.assemble(userFeat, itemFeats.getOrDefault(itemId, Map.of()), cat);
                raw[i] = f;
                for (int d = 0; d < dim; d++) {
                    x[i][d] = (float) f[d];
                }
            }

            float[] ctr = predict(x);
            List<RankedItem> ranked = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                ranked.add(new RankedItem(candidateItemIds.get(i), ctr[i],
                        FeatureAssembler.snapshot(raw[i])));
            }
            ranked.sort(Comparator.comparingDouble(RankedItem::score).reversed());
            return ranked;
        } catch (Exception e) {
            log.warn("ONNX 打分异常,本次回退空结果(由上层用召回分兜底):{}", e.getMessage());
            return List.of();
        }
    }

    /** 隔离诊断沿用同一推理实现，仅消费已冻结的五维特征，不重读在线特征。 */
    public float[] predictSnapshot(float[][] snapshot) throws Exception {
        if (!ready) throw new IllegalStateException("模型尚未就绪");
        return predict(snapshot);
    }

    /** 批量推理,返回正类(点击)概率。 */
    private float[] predict(float[][] x) throws Exception {
        try (OnnxTensor in = OnnxTensor.createTensor(env, x);
             OrtSession.Result result = session.run(Collections.singletonMap(inputName, in), scoreOutput)) {
            // 二分类概率为 [N,2]，取正类列。兼容已有的单列和一维制品。
            for (Map.Entry<String, OnnxValue> e : result) {
                Object v = e.getValue().getValue();
                if (v instanceof float[][] p) {
                    int cols = p.length > 0 ? p[0].length : 0;
                    if (cols != 1 && cols != 2) {
                        throw new IllegalStateException("排序输出列数异常");
                    }
                    float[] out = new float[p.length];
                    int posCol = cols >= 2 ? cols - 1 : 0;
                    for (int i = 0; i < p.length; i++) {
                        out[i] = p[i][posCol];
                    }
                    return checked(out, x.length);
                }
                if (v instanceof float[] p1) {
                    return checked(p1, x.length);
                }
            }
            throw new IllegalStateException("ONNX 输出无可用浮点张量");
        }
    }

    /** 启动探针和在线请求执行相同校验，异常概率不参与排序。 */
    private static float[] checked(float[] scores, int rows) {
        if (scores.length != rows) {
            throw new IllegalStateException("排序输出行数异常");
        }
        for (float score : scores) {
            if (!Float.isFinite(score) || score < 0 || score > 1) {
                throw new IllegalStateException("排序概率异常");
            }
        }
        return scores;
    }

    private static byte[] readModel(String path) throws Exception {
        if (path.startsWith("classpath:")) {
            String cp = path.substring("classpath:".length());
            try (InputStream in = OnnxRankService.class.getClassLoader().getResourceAsStream(cp)) {
                if (in == null) {
                    throw new IllegalStateException("classpath 未找到模型: " + cp);
                }
                return in.readAllBytes();
            }
        }
        return Files.readAllBytes(Path.of(path));
    }

    @PreDestroy
    void close() {
        ready = false;
        try {
            if (session != null) {
                session.close();
            }
        } catch (Exception ignore) {
            log.warn("ONNX 会话关闭异常");
        } finally {
            session = null;
        }
    }
}
