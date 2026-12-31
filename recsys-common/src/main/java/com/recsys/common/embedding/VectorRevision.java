package com.recsys.common.embedding;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 读写共用同一版本规则。形状相同并不能证明输入、词表、池化和训练集兼容。 */
public record VectorRevision(String scope, String dataset, long cutoffSeconds, String version) {
    // 仅该公开快照允许离线批量编码。线上只认摘要，不能拿在线请求调用外部服务。
    public static final String PUBLIC_MOVIES = "30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8";
    public static final long PUBLIC_CUTOFF = 1537799250L;
    public static final String CATALOG_MODEL = "text-embedding-3-large";

    /** 独立的公开电影编码空间，版本包含维度和归一化口径。 */
    public static VectorRevision publicMovies(String scope) {
        return derive(scope, PUBLIC_MOVIES, PUBLIC_CUTOFF, "openai/" + CATALOG_MODEL + "/768/l2/v1");
    }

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
        return derive(scope, dataset, cutoffSeconds, model);
    }

    private static VectorRevision derive(String scope, String dataset, long cutoffSeconds, String model) {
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
