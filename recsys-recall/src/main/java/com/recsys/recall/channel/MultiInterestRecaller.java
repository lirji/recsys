package com.recsys.recall.channel;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pgvector.PGvector;
import com.recsys.common.recall.RecallChannel;
import com.recsys.common.recall.RecallContext;
import com.recsys.common.recall.RecallItem;
import com.recsys.recall.PublishedRecall;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.persistence.model.VectorMatch;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.recsys.recall.persistence.mapper.derived.EmbeddingMapper;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** MIND 多兴趣召回：时间序列 → ONNX K 个兴趣向量 → 逐兴趣 pgvector 近邻 → item 取最大相似度。 */
@Component
public class MultiInterestRecaller implements ChannelRecaller {

    private static final Logger timing = LoggerFactory.getLogger("recsys.recall.timing");
    private static final Logger log = LoggerFactory.getLogger(MultiInterestRecaller.class);

    private final EmbeddingMapper mapper;
    private final RecallProperties props;
    private OrtEnvironment env;
    private OrtSession session;
    private Map<Long, Long> itemVocab = Map.of();
    private String modelVersion;
    private String inputName;
    private String outputName;
    private int maxHistory;
    private int numInterests;
    private int dim;
    private volatile boolean ready;

    public MultiInterestRecaller(EmbeddingMapper mapper, RecallProperties props) {
        this.mapper = mapper;
        this.props = props;
    }

    @Override
    public RecallChannel channel() {
        return RecallChannel.MULTI_INTEREST;
    }

    private PublishedRecall publication;

    /** 固定包模式和原 classpath 模式互斥，缺件不能向旧来源取文件。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void bindPublication(PublishedRecall selected) { publication = selected; }

    @PostConstruct
    void load() {
        RecallProperties.MultiInterest cfg = props.getMultiInterest();
        try {
            JsonNode schema = publication == null ? new ObjectMapper().readTree(readBytes(cfg.getSchemaPath()))
                    : publication.artifacts().schema("mind_schema.json");
            if (!"mind".equalsIgnoreCase(required(schema, "algorithm").asText())) {
                throw new IllegalStateException("schema.algorithm 不是 mind");
            }
            modelVersion = required(schema, "model_version").asText();
            maxHistory = required(schema, "max_history").asInt();
            numInterests = required(schema, "num_interests").asInt();
            dim = required(schema, "dim").asInt();
            inputName = schema.path("input_name").asText("history_items");
            outputName = schema.path("output_name").asText("interests");
            if (maxHistory <= 0 || numInterests <= 0 || dim != 64 || modelVersion.isBlank()) {
                throw new IllegalStateException("MIND schema 参数非法");
            }
            itemVocab = loadVocab(publication == null ? open(cfg.getVocabPath())
                    : new java.io.ByteArrayInputStream(publication.artifacts().read("mind_item_vocab.csv")));
            if (itemVocab.isEmpty()) {
                throw new IllegalStateException("MIND item vocab 为空");
            }
            env = OrtEnvironment.getEnvironment();
            try (var options = new OrtSession.SessionOptions()) {
                session = env.createSession(publication == null ? readBytes(cfg.getModelPath())
                        : publication.artifacts().read("mind_user.onnx"), options);
            }
            if (!session.getInputNames().contains(inputName)) {
                throw new IllegalStateException("MIND ONNX 缺输入 " + inputName);
            }
            if (publication != null) {
                if (!modelVersion.equals(publication.model()) || maxHistory > 4096
                        || numInterests > PublishedRecall.MAX_MIND_INTERESTS) {
                    throw new IllegalStateException("多兴趣模型与索引不一致");
                }
                for (float[] interest : predict(encode(List.of(itemVocab.keySet().iterator().next())))) {
                    if (interest.length != dim || !finite(interest)) throw new IllegalStateException("多兴趣输出异常");
                }
            }
            ready = true;
            log.info("MIND 多兴趣模型加载成功:version={},K={},dim={},history={},vocab={}",
                    modelVersion, numInterests, dim, maxHistory, itemVocab.size());
        } catch (Throwable t) {
            ready = false;
            log.warn("MIND 模型加载失败,MULTI_INTEREST 路将返回空: {}", t.toString());
        }
    }

    public boolean isReady() {
        return ready;
    }

    @Override
    public List<RecallItem> recall(RecallContext ctx) {
        if (!ready || ctx.behaviorSequence() == null || ctx.behaviorSequence().isEmpty()) {
            return List.of();
        }
        try {
            long[][] history = encode(ctx.behaviorSequence());
            if (allPad(history[0])) {
                return List.of();
            }
            long inferenceStart = timing.isDebugEnabled() ? System.nanoTime() : 0;
            float[][] interests = predict(history);
            if (inferenceStart != 0) timing.debug("RECALL_MODEL channel=MULTI_INTEREST inferenceUs={}",
                    (System.nanoTime() - inferenceStart) / 1000);
            Map<Long, Double> best = new LinkedHashMap<>();
            int perInterest = Math.max(1, props.getMultiInterest().getPerInterestLimit());
            List<PGvector> vectors = new ArrayList<>(interests.length);
            for (float[] interest : interests) {
                if (interest == null || interest.length != dim || !finite(interest)) {
                    continue;
                }
                vectors.add(new PGvector(interest));
            }
            Consumer<VectorMatch> merge = row -> best.merge(row.itemId(), row.score(), Math::max);
            if (publication != null) {
                publication.forEachMindMatch(vectors, modelVersion, perInterest, merge);
            } else {
                for (var vector : vectors) {
                    mapper.nearestMultiInterestItems(vector, modelVersion, perInterest).forEach(merge);
                }
            }
            return best.entrySet().stream()
                    .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                    .limit(props.getQuota().getMultiInterest())
                    .map(e -> new RecallItem(e.getKey(), e.getValue(), RecallChannel.MULTI_INTEREST))
                    .toList();
        } catch (Exception e) {
            log.debug("MIND 召回失败 user={}: {}", ctx.userId(), e.getMessage());
            return List.of();
        }
    }

    long[][] encode(List<Long> oldestToNewest) {
        long[][] out = new long[1][maxHistory];
        int start = Math.max(0, oldestToNewest.size() - maxHistory);
        int dest = maxHistory - (oldestToNewest.size() - start); // 左侧 PAD,保留最新行为
        for (int i = start; i < oldestToNewest.size(); i++) {
            out[0][dest++] = itemVocab.getOrDefault(oldestToNewest.get(i), 0L);
        }
        return out;
    }

    private float[][] predict(long[][] history) throws Exception {
        try (OnnxTensor input = OnnxTensor.createTensor(env, history);
             OrtSession.Result result = session.run(Collections.singletonMap(inputName, input))) {
            OnnxValue value = result.get(outputName)
                    .orElseThrow(() -> new IllegalStateException("MIND 输出缺张量 " + outputName));
            Object raw = value.getValue();
            if (raw instanceof float[][][] tensor && tensor.length == 1
                    && tensor[0].length == numInterests) {
                return tensor[0];
            }
            throw new IllegalStateException("MIND 输出形状不是 [1,K,D]");
        }
    }

    private static boolean allPad(long[] values) {
        for (long value : values) if (value != 0L) return false;
        return true;
    }

    private static boolean finite(float[] values) {
        for (float value : values) if (!Float.isFinite(value)) return false;
        return true;
    }

    private static Map<Long, Long> loadVocab(InputStream input) throws Exception {
        Map<Long, Long> out = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] p = line.trim().split(",");
                if (p.length != 2 || "item_id".equalsIgnoreCase(p[0].trim())) continue;
                long item = Long.parseLong(p[0].trim());
                long index = Long.parseLong(p[1].trim());
                if (index <= 0 || out.put(item, index) != null) {
                    throw new IllegalStateException("MIND vocab 重复 item 或非正 index: " + line);
                }
            }
        }
        return Map.copyOf(out);
    }

    private static JsonNode required(JsonNode schema, String field) {
        JsonNode value = schema.get(field);
        if (value == null || value.isNull()) throw new IllegalStateException("MIND schema 缺字段 " + field);
        return value;
    }

    private static InputStream open(String path) throws Exception {
        if (path.startsWith("classpath:")) {
            InputStream in = MultiInterestRecaller.class.getClassLoader()
                    .getResourceAsStream(path.substring("classpath:".length()));
            if (in == null) throw new IllegalStateException("classpath 未找到 " + path);
            return in;
        }
        return Files.newInputStream(Path.of(path));
    }

    private static byte[] readBytes(String path) throws Exception {
        try (InputStream in = open(path)) {
            return in.readAllBytes();
        }
    }

    @PreDestroy
    void close() {
        try { if (session != null) session.close(); } catch (Exception ignore) { }
    }
}
