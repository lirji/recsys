package com.recsys.ad;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.TensorInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.content.Item;
import com.recsys.rank.FeatureAssembler;
import com.recsys.rank.SparseFeatureEncoder;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 延迟反馈 DFM ad-CVR 在线打分(A6)。加载离线 {@code train_dfm.py}(Chapelle 2014 带删失联合训练)
 * 导出的 {@code model_dfm_cvr.onnx}——**去偏 pCVR**(该点击终将转化的概率),替代复用推荐 MMoE 头的
 * 有删失偏置 pCVR。
 *
 * <p>在线契约与 {@link DeepFmRankService} 完全一致:双输入 {@code dense}[N,5] + {@code sparse}[N,3],
 * **单输出** {@code pcvr}[N,1];稠密用共享 {@link FeatureAssembler} 装配、稀疏用 {@link SparseFeatureEncoder}
 * 编码(与 train_dfm.py 逐位一致),广告经 {@code ad.item_id} 借用真实 item 的特征。故本类是
 * {@code DeepFmRankService} 的镜像,只是**返回 itemId→pCVR 的 map**、单输出。
 *
 * <p>恒装配、{@link #isReady()} 门控:模型/编码器缺失或加载失败 → 未就绪,{@link #pcvr} 返回空 map,
 * 由 {@code SearchAdsOrchestrator} 保留复用头的 pCVR(优雅降级,架构硬约束:模型失败绝不让请求挂掉)。
 * 关闭时跳过装载，启用时必须由发布配置独立指定已通过隔离校验的清单摘要。
 */
@Service
@EnableConfigurationProperties(AdProperties.class)
public class DfmCvrService {

    private static final Logger log = LoggerFactory.getLogger(DfmCvrService.class);
    private static final String DENSE_INPUT = "dense";
    private static final String SPARSE_INPUT = "sparse";

    private final FeatureService featureService;
    private final ContentService contentService;
    private final AdProperties props;

    private OrtEnvironment env;
    private OrtSession session;
    private SparseFeatureEncoder encoder;
    private volatile boolean ready = false;

    public DfmCvrService(FeatureService featureService, ContentService contentService, AdProperties props) {
        this.featureService = featureService;
        this.contentService = contentService;
        this.props = props;
    }

    private String version = "none";

    @PostConstruct
    void load() {
        var cfg = props.getCvr();
        log.info("广告模型配置 dfm={} upliftCollection={} upliftScoring={}", cfg.isEnabled(),
                props.getUplift().isCollectionEnabled(), props.getUplift().isScoringEnabled());
        if (!cfg.isEnabled()) return;
        try {
            verify(cfg, true);
            ready = true;
            log.info("DFM ad-CVR 校验通过，版本 {}", version);
        } catch (Exception | LinkageError failure) {
            close();
            log.warn("DFM ad-CVR 装载失败，回退原评分，阻断放量，原因 {}", failure.getClass().getSimpleName());
        }
    }

    /** 仅做隔离校验。不会将合成包设为在线就绪，也不会连接特征服务。 */
    static void verifyCandidate(AdProperties.Cvr cfg) throws Exception {
        DfmCvrService candidate = new DfmCvrService(null, null, new AdProperties());
        try {
            candidate.verify(cfg, false);
        } finally {
            candidate.close();
        }
    }

    private void verify(AdProperties.Cvr cfg, boolean online) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        byte[] manifest = checked(cfg.getManifestPath(), cfg.getManifestSha256());
        JsonNode m = mapper.readTree(manifest);
        check(m.path("schemaVersion").asInt() == 1 && m.path("tolerance").asDouble(-1) == 1e-5);
        String mode = m.path("mode").asText();
        check(mode.equals(m.path("dataset").path("mode").asText()));
        check(("APPROVED".equals(mode) && !m.path("dataset").path("approvalRef").asText().isBlank())
                || (!online && "SYNTHETIC".equals(mode)));
        JsonNode files = m.path("files");
        byte[] schema = checked(cfg.getSchemaPath(), files.path("dfm_cvr_schema.json").asText());
        byte[] vocab = checked(cfg.getVocabPath(), files.path("dfm_cvr_category_vocab.json").asText());
        byte[] model = checked(cfg.getModelPath(), files.path("model_dfm_cvr.onnx").asText());
        JsonNode contract = mapper.readTree(schema);
        check("dfm_cvr".equals(contract.path("model").asText()) && !contract.path("semantic_id").asBoolean(true)
                && contract.path("dense_order").equals(mapper.valueToTree(FeatureAssembler.FEATURE_ORDER))
                && contract.path("sparse_order").equals(mapper.valueToTree(List.of("user_id", "item_id", "category")))
                && contract.path("user_buckets").asInt() == 5000 && contract.path("item_buckets").asInt() == 20000);
        encoder = SparseFeatureEncoder.fromBytes(schema, vocab);
        check(encoder.width() == 3 && contract.path("sparse_cardinalities").equals(
                mapper.valueToTree(List.of(5000, 20000, encoder.categoryVocabSize() + 1))));
        env = OrtEnvironment.getEnvironment();
        try (var options = new OrtSession.SessionOptions()) {
            session = env.createSession(model, options);
        }
        check(session.getInputNames().equals(Set.of(DENSE_INPUT, SPARSE_INPUT))
                && session.getOutputNames().equals(Set.of("pcvr")));
        tensor((TensorInfo)session.getInputInfo().get(DENSE_INPUT).getInfo(), OnnxJavaType.FLOAT, 5);
        tensor((TensorInfo)session.getInputInfo().get(SPARSE_INPUT).getInfo(), OnnxJavaType.INT64, 3);
        tensor((TensorInfo)session.getOutputInfo().get("pcvr").getInfo(), OnnxJavaType.FLOAT, 1);
        double[] defaults = FeatureAssembler.assemble(Map.of(), Map.of(), null, encoder.denseOrder());
        double expected = m.path("probe").asDouble(-1);
        check(expected >= 0 && expected <= 1);
        for (int n : List.of(1, 3)) {
            float[][] dense = new float[n][5];
            long[][] sparse = new long[n][3];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < defaults.length; j++) dense[i][j] = (float) defaults[j];
                sparse[i] = encoder.encode(42, 1, null);
            }
            for (float actual : predict(dense, sparse)) check(Math.abs(actual - expected) <= 1e-5);
        }
        version = cfg.getManifestSha256();
    }

    private static void tensor(TensorInfo info, OnnxJavaType type, int width) {
        check(info.type == type && Arrays.equals(info.getShape(), new long[]{-1, width}));
    }

    private static byte[] checked(String path, String expected) throws Exception {
        check(expected != null && expected.matches("[a-f0-9]{64}"));
        byte[] data = readModel(path);
        check(expected.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))));
        return data;
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalStateException("DFM 包校验未通过");
    }

    /** 热更新了候选清单后应重新启动验证，禁止继续以新版本名使用旧模型。 */
    public boolean isReady() {
        return ready && props.getCvr().isEnabled() && version.equals(props.getCvr().getManifestSha256());
    }

    String version() {
        return version;
    }

    /**
     * 批量算候选广告(经 item)的去偏 pCVR∈[0,1]。未就绪/异常 → 空 map(调用方保留复用头 pCVR)。
     *
     * @param userId  用户
     * @param itemIds 候选广告关联的 item id(已去重)
     * @return itemId → pCVR
     */
    public Map<Long, Double> pcvr(long userId, List<Long> itemIds) {
        if (!isReady() || itemIds == null || itemIds.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Long, Item> items = contentService.findByIds(itemIds);
            Map<String, Double> userFeat = featureService.userFeatures(userId);
            Map<Long, Map<String, Double>> itemFeats = featureService.itemFeatures(itemIds);

            int n = itemIds.size();
            List<String> denseOrder = encoder.denseOrder();
            int dim = denseOrder.size();
            float[][] dense = new float[n][dim];
            long[][] sparse = new long[n][3];
            for (int i = 0; i < n; i++) {
                long itemId = itemIds.get(i);
                Item it = items.get(itemId);
                String cat = it == null ? null : it.category();
                double[] f = FeatureAssembler.assemble(userFeat, itemFeats.getOrDefault(itemId, Map.of()), cat, denseOrder);
                for (int d = 0; d < dim; d++) {
                    dense[i][d] = (float) f[d];
                    check(Float.isFinite(dense[i][d]));
                }
                sparse[i] = encoder.encode(userId, itemId, cat);
            }

            float[] pcvr = predict(dense, sparse);
            Map<Long, Double> result = new HashMap<>(n);
            for (int i = 0; i < n; i++) {
                result.put(itemIds.get(i), (double) pcvr[i]);
            }
            return result;
        } catch (Exception e) {
            log.warn("DFM ad-CVR 打分异常,本次退回空(调用方保留复用头 pCVR):{}", e.getMessage());
            return Map.of();
        }
    }

    /** 双输入批量推理,返回 pCVR;DFM CVR 头输出必须是 [N,1]。 */
    private float[] predict(float[][] dense, long[][] sparse) throws Exception {
        Map<String, OnnxTensor> inputs = new HashMap<>();
        try (OnnxTensor d = OnnxTensor.createTensor(env, dense);
             OnnxTensor s = OnnxTensor.createTensor(env, sparse)) {
            inputs.put(DENSE_INPUT, d);
            inputs.put(SPARSE_INPUT, s);
            try (OrtSession.Result result = session.run(inputs)) {
                float[][] p = (float[][]) result.get("pcvr").orElseThrow().getValue();
                check(p.length == dense.length);
                float[] out = new float[p.length];
                for (int i = 0; i < p.length; i++) {
                    check(p[i].length == 1 && p[i][0] >= 0 && p[i][0] <= 1);
                    out[i] = p[i][0];
                }
                return out;
            }
        }
    }

    private static byte[] readModel(String path) throws Exception {
        if (path.startsWith("classpath:")) {
            String cp = path.substring("classpath:".length());
            try (InputStream in = DfmCvrService.class.getClassLoader().getResourceAsStream(cp)) {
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
            // 关闭失败无所谓
        }
    }
}
