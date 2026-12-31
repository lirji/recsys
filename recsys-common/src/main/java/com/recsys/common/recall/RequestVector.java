package com.recsys.common.recall;

/** 仅在一次请求内跨召回线程共享。禁止跨用户或发布版本读取，日志不展开向量。 */
public final class RequestVector {
    private final long user;
    private final String version;
    private final float[] values;

    public RequestVector(long user, String version, float[] values) {
        if (user <= 0 || version == null || !version.matches("[0-9a-f]{64}") || values.length != 768)
            throw new IllegalArgumentException("请求向量标识或维度无效");
        this.user = user;
        this.version = version;
        this.values = values.clone();
        double norm = 0;
        for (float v : this.values) norm += (double) v * v;
        if (!Double.isFinite(norm) || Math.abs(norm - 1) > 0.001)
            throw new IllegalArgumentException("请求向量未归一化");
    }

    /** 读取者只能拿到副本，召回与排序互不影响。 */
    public float[] valuesFor(long user, String version) {
        if (this.user != user || !this.version.equals(version)) throw new IllegalArgumentException("请求向量归属不符");
        return values.clone();
    }
}
