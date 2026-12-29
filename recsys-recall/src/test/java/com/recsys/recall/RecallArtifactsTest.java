package com.recsys.recall;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.*;

/** 不依赖训练文件的挂载契约，覆盖摘要、目录逃逸、损坏及多义 JSON。 */
class RecallArtifactsTest {
    @TempDir Path root;
    private final Map<String, String> files = new TreeMap<>();

    private String write(String name, String content) throws Exception {
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(root.resolve(name), bytes);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private String manifest() throws Exception {
        return write("manifest.json", new ObjectMapper().writeValueAsString(Map.of("host", "rec-engine",
                "schemaVersion", 1, "scope", "sample", "datasetId", "d".repeat(64), "files", files)));
    }

    private void prepare() throws Exception {
        for (String name : List.of("user_tower.onnx", "tower_schema.json", "mind_user.onnx", "mind_schema.json",
                "mind_item_vocab.csv", "lightgcn_schema.json", "tiger.onnx", "tiger_schema.json", "item_tower.csv",
                "mind_item_embedding.csv", "graph_user_embedding.csv", "graph_item_embedding.csv", "item_semantic_id.csv")) {
            files.put(name, write(name, "{}"));
        }
    }

    @Test void bindsActualBytesAndAllowsOnlyDeclaredNames() throws Exception {
        prepare();
        var bundle = new RecallArtifacts(root, manifest());
        assertThat(bundle.scope()).isEqualTo("sample");
        assertThat(bundle.schema("mind_schema.json").isObject()).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> bundle.read("../mind_schema.json"));
        write("user_tower.onnx", "{ }");
        assertThatIllegalArgumentException().isThrownBy(() -> bundle.read("user_tower.onnx"));
        Files.delete(root.resolve("mind_schema.json"));
        Files.createSymbolicLink(root.resolve("mind_schema.json"), root.resolve("tower_schema.json"));
        assertThatIllegalArgumentException().isThrownBy(() -> bundle.read("mind_schema.json"));
        assertThat(bundle.read("tiger.onnx")).hasSize(2);
    }

    @Test void rejectsAmbiguousOrPartialInput() throws Exception {
        prepare();
        assertThatIllegalArgumentException().isThrownBy(() -> new RecallArtifacts(root, "e".repeat(64)));
        for (String text : List.of("{\"x\":1,\"x\":2}", "{}{}")) {
            files.put("tiger_schema.json", write("tiger_schema.json", text));
            var bundle = new RecallArtifacts(root, manifest());
            assertThatThrownBy(() -> bundle.schema("tiger_schema.json")).isInstanceOf(IOException.class);
        }
        files.remove("mind_user.onnx");
        assertThatIllegalArgumentException().isThrownBy(() -> new RecallArtifacts(root, manifest()));
        assertThatIllegalArgumentException().isThrownBy(() -> new RecallArtifacts(root, write("manifest.json", " ")));
    }
}
