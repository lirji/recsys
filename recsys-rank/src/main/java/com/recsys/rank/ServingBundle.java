package com.recsys.rank;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Set;

/** 引擎五维排序包 v1。只接收独立配置的清单摘要，绝不回到另一份模型或词表。 */
final class ServingBundle {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String MODEL = "model/model.onnx";
    private static final String ORDER = "model/feature_order.json";
    private static final Set<String> EXPECTED = Set.of(MODEL, ORDER);

    private ServingBundle() {}

    /** 对实际交给推理引擎的同一份字节核验，避免核验后重新打开路径。 */
    static byte[] load(String directory, String expectedDigest) throws Exception {
        return verified(directory, expectedDigest).model();
    }

    record Loaded(byte[] model, String scope, String dataset, String feature, String vector, String probe) {}

    /** 元信息与实际会话使用相同清单，准入不能重读一个已被替换的文件。 */
    static Loaded verified(String directory, String expectedDigest) throws Exception {
        require(directory != null && !directory.isBlank() && expectedDigest != null);
        Path root = Path.of(directory);
        require(root.isAbsolute() && root.normalize().equals(root) && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS));
        byte[] manifest = read(root.resolve("manifest.json"), expectedDigest, 65536);
        JsonNode header = JSON.readTree(manifest);
        require(header != null && header.path("schemaVersion").isInt() && header.path("schemaVersion").intValue() == 1);
        require("rec-engine".equals(header.path("host").textValue()));
        for (String key : Set.of("bundleId", "scope", "datasetId", "featureVersion", "vectorVersion", "codeRevision")) {
            require(header.path(key).isTextual() && !header.get(key).textValue().isBlank());
        }
        JsonNode strategies = header.path("strategies");
        require(strategies.isArray() && strategies.size() == 1);
        JsonNode rank = strategies.get(0);
        require("onnx".equals(rank.path("code").textValue()) && rank.path("required").isBoolean()
                && rank.path("required").booleanValue() && rank.path("probeRef").isTextual()
                && !rank.path("probeRef").textValue().isBlank());
        var hashes = new HashMap<String, String>();
        require(rank.path("files").isArray());
        for (JsonNode file : rank.get("files")) {
            String path = file.path("path").textValue();
            require(path != null && EXPECTED.contains(path) && file.path("sha256").isTextual());
            require(hashes.put(path, file.get("sha256").textValue()) == null);
        }
        require(hashes.keySet().equals(EXPECTED));
        require(Files.isDirectory(root.resolve("model"), LinkOption.NOFOLLOW_LINKS));
        JsonNode order = JSON.readTree(read(root.resolve(ORDER), hashes.get(ORDER), 65536));
        require(order.equals(JSON.valueToTree(FeatureAssembler.FEATURE_ORDER)));
        return new Loaded(read(root.resolve(MODEL), hashes.get(MODEL), 256 * 1024 * 1024),
                header.get("scope").textValue(), header.get("datasetId").textValue(),
                header.get("featureVersion").textValue(), header.get("vectorVersion").textValue(),
                rank.get("probeRef").textValue());
    }

    /** 只验证一次并把同一份受限字节交给固定契约的加载器。 */
    static byte[] read(Path path, String expected, int limit) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
        long size = Files.size(path);
        require(size > 0 && size <= limit);
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes((int) size);
            require(data.length == size && in.read() == -1 && digest(data).equals(expected));
            return data;
        }
    }

    static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("排序制品不满足引擎契约");
        }
    }
}
