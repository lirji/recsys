package com.recsys.offline;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetRecallMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetRecallMapper.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.recall.RecallArtifacts;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 读取外部固定摘要的召回包，在隔离库内按完整包发布。不能混入旧导入的清场语义。 */
public final class DatasetRecallJob implements OfflineJob {
    static final String NAME = "dataset-recall";
    private final DatasetRecallMapper mapper;

    public DatasetRecallJob(@Value("${DATASET_JDBC_URL:}") String url,
                            @Value("${DATASET_DB_USER:}") String user,
                            @Value("${DATASET_DB_PASSWORD:}") String password) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        var source = new DriverManagerDataSource(url, user, password);
        mapper = new SqlSessionTemplate(SpringSqlSessions.create(source,
                "classpath*:mapper/offline/dataset/*.xml")).getMapper(DatasetRecallMapper.class);
    }

    @Override public String name() { return NAME; }

    /** 先校验所有字节与输入契约，分批写入，最终按发布视图内的真实数量核对。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        RecallArtifacts group;
        Inputs inputs;
        try {
            group = new RecallArtifacts(Path.of(JobArguments.text(args, "bundle-dir", "")),
                    JobArguments.text(args, "bundle-sha256", ""));
            require(group.scope().equals(JobArguments.text(args, "scope", ""))
                    && group.dataset().equals(JobArguments.text(args, "dataset-id", "")));
            inputs = inspect(group);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID, invalid);
        }
        var header = new Header(group.digest(), group.scope(), group.dataset(), inputs.version);
        var counts = new Counts(inputs.tower.size(), inputs.mind.size(), inputs.users.size(),
                inputs.items.size(), inputs.codes.size());
        mapper.start(header);
        if (mapper.counts(header) == null) throw new PublicErrorException(ErrorCode.JOB_R9_VERSION_MISMATCH);
        if (!mapper.published(header)) {
            write(group.digest(), inputs.tower, mapper::tower);
            write(group.digest(), inputs.mind, mapper::mind);
            write(group.digest(), inputs.users, mapper::graphUser);
            write(group.digest(), inputs.items, mapper::graphItem);
            write(group.digest(), inputs.codes, mapper::codes);
        }
        // 明细表仅开放追加，孤儿会被写入端过滤；缺一条都不能发布。
        if (!counts.equals(mapper.counts(header))) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
        if (mapper.publish(header) != 1 && !mapper.published(header)) {
            throw new PublicErrorException(ErrorCode.JOB_STATUS_WRITE_FAILED);
        }
        LoggerFactory.getLogger(DatasetRecallJob.class).info("召回包已发布 bundle={} counts={}", group.digest(), counts);
    }

    private static <T> void write(String bundle, List<T> rows, BiFunction<String, List<T>, Integer> insert) {
        for (int i = 0; i < rows.size(); i += 500) {
            insert.apply(bundle, rows.subList(i, Math.min(i + 500, rows.size())));
        }
    }

    record Inputs(String version, List<Vector> tower, List<Vector> mind, List<Vector> users,
                  List<Vector> items, List<Code> codes) {}

    static Inputs inspect(RecallArtifacts group) throws IOException {
        var tower = group.schema("tower_schema.json");
        var mind = group.schema("mind_schema.json");
        var graph = group.schema("lightgcn_schema.json");
        var tiger = group.schema("tiger_schema.json");
        // 训练导出字段按整数解析，避免 JSON 浮点截断、字符串隐式转换或错误尺寸导致分配失控。
        integers(tower, "user_buckets", "dim");
        integers(graph, "contract_version", "dim", "users", "items");
        integers(mind, "contract_version", "dim", "pad_index", "max_history", "num_interests");
        integers(tiger, "levels", "codes", "vocab", "max_hist", "max_len", "pad", "bos", "code_token_base");
        require(graph.path("contract_version").asInt() == 1 && mind.path("contract_version").asInt() == 1
                && mind.path("max_history").asInt() <= 4096 && mind.path("num_interests").asInt() <= 64
                && tiger.path("max_len").asInt() <= 4096);
        String version = graph.path("model_version").textValue();
        require(version != null && version.matches("[A-Za-z0-9_.-]{1,128}")
                && version.equals(mind.path("model_version").textValue()));
        require("two_tower".equals(tower.path("model").textValue()) && tower.path("user_buckets").asInt() > 0
                && tower.path("dim").asInt() == 64 && "mind".equals(mind.path("algorithm").textValue())
                && mind.path("dim").asInt() == 64 && mind.path("pad_index").asInt(-1) == 0
                && mind.path("max_history").asInt() > 0 && mind.path("num_interests").asInt() > 0
                && "lightgcn".equals(graph.path("algorithm").textValue()) && graph.path("dim").asInt() == 64);
        int size = tiger.path("codes").asInt(), base = tiger.path("code_token_base").asInt();
        require("tiger".equals(tiger.path("model").textValue()) && tiger.path("levels").asInt() == 3
                && size > 0 && size <= 65536 && base > tiger.path("bos").asInt(-1)
                && tiger.path("bos").asInt(-1) > tiger.path("pad").asInt(-1) && tiger.path("pad").asInt(-1) >= 0
                && tiger.path("vocab").asLong() == base + 3L * size && tiger.path("max_hist").asInt() > 0
                && 3L * tiger.path("max_hist").asInt() + 4 <= tiger.path("max_len").asInt());
        var towers = vectors(group, "item_tower.csv", null, null);
        var minds = vectors(group, "mind_item_embedding.csv", version, "item_id");
        var users = vectors(group, "graph_user_embedding.csv", version, "id");
        var items = vectors(group, "graph_item_embedding.csv", version, "id");
        require(users.size() == graph.path("users").asInt() && items.size() == graph.path("items").asInt());
        var vocab = new HashSet<Long>();
        var tokens = new HashSet<Integer>();
        try (var input = reader(group, "mind_item_vocab.csv")) {
            require("item_id,item_idx".equals(input.readLine()));
            String row;
            while ((row = input.readLine()) != null) {
                String[] fields = row.split(",", -1);
                require(fields.length == 2 && vocab.add(Long.parseLong(fields[0])));
                int token = Integer.parseInt(fields[1]);
                require(token >= 1 && token <= minds.size() && tokens.add(token));
            }
        }
        require(vocab.equals(minds.stream().map(Vector::id).collect(Collectors.toSet())));
        var ids = new HashSet<Long>();
        var codes = new ArrayList<Code>();
        try (var input = reader(group, "item_semantic_id.csv")) {
            require("item_id,c0,c1,c2".equals(input.readLine()));
            String row;
            while ((row = input.readLine()) != null) {
                var fields = row.split(",", -1);
                require(fields.length == 4 && ids.size() < 100000);
                long id = Long.parseLong(fields[0]);
                require(id > 0 && ids.add(id));
                int[] values = Arrays.stream(fields, 1, 4).mapToInt(Integer::parseInt).toArray();
                for (int c : values) require(c >= 0 && c < size);
                codes.add(new Code(id, values[0], values[1], values[2]));
            }
        }
        require(!codes.isEmpty());
        // 在占用独占发布槽之前实际执行。训练文件虽能核对摘要，词表越界、无效 ONNX 与错版形状仍需验证。
        long[] history = new long[mind.path("max_history").asInt()];
        history[history.length - 1] = tokens.size();
        var first = codes.getFirst();
        probe(group, "user_tower.onnx", tower.path("input_name").textValue(), "user_vec",
                new long[]{tower.path("user_buckets").asInt() - 1}, 1, 64);
        probe(group, "mind_user.onnx", mind.path("input_name").textValue(), mind.path("output_name").textValue(),
                history, mind.path("num_interests").asInt(), 64);
        probe(group, "tiger.onnx", "tokens", "logits", new long[]{base + first.c0(), base + size + first.c1(),
                base + 2L * size + first.c2(), tiger.path("bos").asInt()}, 4, tiger.path("vocab").asInt());
        return new Inputs(version, towers, minds, users, items, codes);
    }

    private static List<Vector> vectors(RecallArtifacts group, String name, String version, String key) throws IOException {
        var result = new ArrayList<Vector>();
        Set<Long> ids = new HashSet<>();
        int offset = version == null ? 0 : 1;
        try (var input = reader(group, name)) {
            if (version != null) {
                String header = "model_version," + key + IntStream.range(0, 64)
                        .mapToObj(i -> ",v" + i).collect(Collectors.joining());
                require(header.equals(input.readLine()));
            }
            String row;
            while ((row = input.readLine()) != null) {
                String[] fields = row.split(",", -1);
                require(fields.length == 65 + offset && (version == null || version.equals(fields[0])));
                long id = Long.parseLong(fields[offset]);
                require(id > 0 && ids.size() < 100000 && ids.add(id));
                float[] vector = new float[64];
                double norm = 0;
                for (int i = 0; i < vector.length; i++) {
                    float value = Float.parseFloat(fields[1 + offset + i]);
                    vector[i] = value;
                    norm += value * value;
                }
                require(norm >= 0.81 && norm <= 1.21);
                result.add(new Vector(id, Arrays.toString(vector)));
            }
        }
        require(!result.isEmpty());
        return result;
    }

    private static BufferedReader reader(RecallArtifacts group, String name) throws IOException {
        return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(group.read(name)), StandardCharsets.UTF_8));
    }

    /** 用真实物品和词表边界检查输入以及整个输出张量，防止发布后才发现读写两侧不兼容。 */
    private static void probe(RecallArtifacts group, String file, String input, String output, long[] sample,
                              int rows, int width) throws IOException {
        var env = OrtEnvironment.getEnvironment();
        require(input != null && output != null);
        try (var options = new OrtSession.SessionOptions();
             var session = env.createSession(group.read(file), options);
             var tensor = OnnxTensor.createTensor(env, new long[][] {sample})) {
            require(session.getInputNames().equals(Set.of(input)) && session.getOutputNames().equals(Set.of(output)));
            try (var result = session.run(java.util.Map.of(input, tensor))) {
                var value = result.get(0).getValue();
                float[][] vectors;
                if ("user_tower.onnx".equals(file) && value instanceof float[][] tower) vectors = tower;
                else if (!"user_tower.onnx".equals(file) && value instanceof float[][][] batch && batch.length == 1) vectors = batch[0];
                else throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
                require(vectors.length == rows);
                for (float[] vector : vectors) {
                    require(vector.length == width);
                    double norm = 0;
                    for (float v : vector) norm += (double) v * v;
                    require(Double.isFinite(norm) && norm > 0);
                }
            }
        } catch (OrtException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID, invalid);
        }
    }

    private static void integers(com.fasterxml.jackson.databind.JsonNode schema, String... names) {
        for (String name : names) require(schema.path(name).isInt());
    }

    private static void require(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
