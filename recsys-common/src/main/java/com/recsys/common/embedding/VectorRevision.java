package com.recsys.common.embedding;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 读写共用同一版本规则。形状相同并不能证明输入、词表、池化和训练集兼容。 */
public record VectorRevision(String scope, String dataset, long cutoffSeconds, String version) {
    public VectorRevision {
        if (scope == null || !scope.matches("[a-zA-Z0-9_-]{1,48}") || dataset == null
                || !dataset.matches("[a-f0-9]{64}") || cutoffSeconds <= 0
                || version == null || !version.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("向量版本缺少有效的范围、数据集、时间或摘要");
        }
    }

    /** 保持与已生成的 title-genres-v1 / mean-positive-v2 版本逐字节兼容。 */
    public static VectorRevision of(String scope, String dataset, long cutoffSeconds, EmbeddingClient client) {
        String model = client.indexSpace();
        if (client.dimension() != 768 || model == null || model.isBlank()) {
            throw new IllegalArgumentException("向量编码空间未就绪");
        }
        String input = "title-genres-v1/mean-positive-v2/" + model + "/" + scope + "/" + dataset + "/" + cutoffSeconds;
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
            return new VectorRevision(scope, dataset, cutoffSeconds, hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
