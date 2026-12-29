package com.recsys.common.constant;

import java.util.UUID;

/** 发布编号限定单个范围与单次构建。空范围只允许由旧读路径自行处理。 */
public record FeatureRelease(String scope, UUID generation) {
    public FeatureRelease {
        if (scope == null || !scope.matches("[a-zA-Z0-9_-]{1,48}") || generation == null) {
            throw new IllegalArgumentException("特征发布范围或版本无效");
        }
    }

    /** 禁止使用任意 Redis 键作为读前缀。 */
    public static FeatureRelease parse(String value) {
        String[] parts = value.split(":", -1);
        if (parts.length != 2) throw new IllegalArgumentException("特征发布编号无效");
        var release = new FeatureRelease(parts[0], UUID.fromString(parts[1]));
        if (!release.id().equals(value)) throw new IllegalArgumentException("特征发布编号不规范");
        return release;
    }

    /** 只接受完整发布清单，拒绝空壳、错误版本、缺分区以及截断摘要。 */
    public static boolean validManifest(String value) {
        // v3 额外包含 i2i、u2u、Swing、文档、词干与原词数量，任意一个为零都不能读。
        if (value == null || value.length() > 448) return false;
        return value.matches("v2[|][0-9a-f]{64}([|][1-9][0-9]{0,11}){5}[|][0-9a-f]{64}")
                || value.matches("v3[|][0-9a-f]{64}([|][1-9][0-9]{0,11}){11}[|][0-9a-f]{64}")
                || value.matches("v4[|][0-9a-f]{64}([|][1-9][0-9]{0,11}){12}([|][0-9a-f]{64}){3}");
    }

    /** 仅 v4 同时核验了冻结曝光摘要、模型内容与观测条数。 */
    public static String banditDigest(String value) {
        if (!validManifest(value) || !value.startsWith("v4|")) return null;
        String[] fields = value.split("[|]");
        return fields[fields.length - 2];
    }

    /** 旧配置保持原键。版本化读方不得在某类索引缺失时回读其他版本。 */
    public static String checkedPrefix(String id, String policy, java.util.function.Function<String, String> read) {
        if (id.isEmpty()) return "";
        var selected = parse(id);
        if (!"v2".equals(policy) || !validManifest(read.apply(selected.manifest()))) {
            throw new IllegalStateException("特征清单不完整或反馈口径不符");
        }
        return selected.prefix();
    }

    public String id() { return scope + ":" + generation; }
    public String prefix() { return "rec:" + id() + ":"; }
    public String pointer() { return "rec:" + scope + ":active"; }
    public String manifest() { return prefix() + "manifest"; }
}
