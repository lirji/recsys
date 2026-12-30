package com.recsys.recengine;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.rank.OnnxRankService.Identity;
import java.util.function.Supplier;

/** 仅暴露已核对会话的版本和纯推理函数，不能读特征库、切换模型或访问业务编排。 */
record DiagnosticModel(Supplier<Identity> identity, Predictor predictor) {
    interface Predictor {
        float[] score(float[][] features) throws Exception;
    }

    static final DiagnosticModel ABSENT = new DiagnosticModel(() -> null, x -> {
        throw new IllegalStateException("未配置诊断模型");
    });

    /** 不接受未挂载清单的默认模型、其他数据集或其他发布代。 */
    Identity eligible(FeatureRelease release) {
        var current = identity.get();
        return current != null && release.scope().equals(current.scope())
                && DiagnosticSnapshotReader.DATASET.equals(current.dataset())
                && release.id().equals(current.feature()) && "none".equals(current.vector())
                && "catalog-a".equals(current.probe()) ? current : null;
    }
}
