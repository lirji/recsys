package com.recsys.rank;

/** 从最终引擎 JAR 离线执行同一装载与推理探针，无需连接数据库或注册服务。 */
public final class ServingBundleProbe {
    private ServingBundleProbe() {}

    /** 参数为只读模型目录和独立批准的清单摘要。失败时进程必须返回非零。 */
    public static void main(String[] args) {
        if (args.length != 2) {
            throw new IllegalArgumentException("必须指定制品目录和清单摘要");
        }
        var properties = new RankProperties();
        properties.setOnnxBundleDir(args[0]);
        properties.setOnnxBundleSha256(args[1]);
        // 仅验证加载时的固定张量，不调用依赖在线特征与内容的 rank。
        var service = new OnnxRankService(null, null, properties);
        try {
            service.load();
            if (!service.isReady()) {
                throw new IllegalStateException("最终引擎包推理探针失败");
            }
            System.out.println("READY onnx " + service.artifact());
        } finally {
            service.close();
        }
    }
}
