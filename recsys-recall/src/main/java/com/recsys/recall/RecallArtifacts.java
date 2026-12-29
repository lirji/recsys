package com.recsys.recall;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;

/** 召回包 v1。受控配置指定清单摘要，模型与入库文件按实际消费的字节分别校验。 */
public final class RecallArtifacts {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> INPUTS = Set.of("user_tower.onnx", "tower_schema.json",
            "mind_user.onnx", "mind_schema.json", "mind_item_vocab.csv", "lightgcn_schema.json",
            "tiger.onnx", "tiger_schema.json", "item_tower.csv", "mind_item_embedding.csv",
            "graph_user_embedding.csv", "graph_item_embedding.csv", "item_semantic_id.csv");
    private final Path directory;
    private final JsonNode files;
    private final String digest;
    private final String scope;
    private final String dataset;

    /** 清单必须位于本地独立目录。绝不根据其内容访问额外文件或网络地址。 */
    public RecallArtifacts(Path directory, String digest) throws IOException {
        require(directory.isAbsolute() && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && directory.normalize().equals(directory) && digest != null && digest.matches("[a-f0-9]{64}"));
        this.directory = directory;
        this.digest = digest;
        var root = JSON.readTree(checked("manifest.json", digest, 32768));
        require(root != null && root.isObject() && root.size() == 5 && root.path("schemaVersion").isInt() && root.path("schemaVersion").intValue() == 1
                && "rec-engine".equals(root.path("host").textValue()));
        scope = root.path("scope").textValue();
        dataset = root.path("datasetId").textValue();
        require(scope != null && scope.matches("[a-zA-Z0-9_-]{1,48}") && dataset != null && dataset.matches("[a-f0-9]{64}"));
        files = root.path("files");
        require(files.isObject() && files.size() == INPUTS.size());
        for (String name : INPUTS) {
            require(files.path(name).isTextual() && files.get(name).textValue().matches("[a-f0-9]{64}"));
        }
    }

    public String digest() { return digest; }
    public String scope() { return scope; }
    public String dataset() { return dataset; }

    /** 单路启动只读该路需要的受控文件，模型目录可不含训练 CSV。 */
    public byte[] read(String name) throws IOException {
        require(INPUTS.contains(name));
        int cap = name.endsWith(".json") ? 65536 : 64 * 1024 * 1024;
        return checked(name, files.get(name).textValue(), cap);
    }

    /** 结构文件与清单一样拒绝重复键和尾随值。 */
    public JsonNode schema(String name) throws IOException {
        require(name.endsWith("_schema.json"));
        JsonNode schema = JSON.readTree(read(name));
        require(schema != null && schema.isObject());
        return schema;
    }

    private byte[] checked(String name, String hash, int cap) throws IOException {
        return verifiedBytes(directory.resolve(name), hash, cap);
    }

    /** 同一目录下的其他本地模型共用文件上限和读取后摘要检查。 */
    static byte[] verifiedBytes(Path file, String hash, int cap) throws IOException {
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
        long length = Files.size(file);
        require(length > 0 && length <= cap);
        try (var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = source.readNBytes((int) length);
            require(bytes.length == length && source.read() < 0
                    && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(hash));
            return bytes;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("召回清单或文件校验不通过");
    }
}
