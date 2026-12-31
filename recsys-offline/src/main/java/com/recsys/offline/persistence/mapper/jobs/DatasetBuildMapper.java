package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;
import java.util.UUID;

/** 构建仅写入专用运行账，不修改训练库或线上服务。 */
public interface DatasetBuildMapper {
    record Receipt(UUID runId, String manifestSha) {}

    /** 导出及质量检查只接受对应目标的成功清单。 */
    Receipt receipt(@Param("planId") String planId, @Param("target") String target);

    /** 仅定位本计划尚可控制的运行，成功后仅允许通过 RUN 回查。 */
    UUID runId(String planId);

    /** 由运行关联计划取得范围，不接受外部传入的发布目标。 */
    int publish(@Param("runId") UUID runId, @Param("digest") String digest,
                @Param("parts") int parts, @Param("rows") long rows);
}
