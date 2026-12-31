package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;
import java.util.UUID;

/** 投影端只读来源授权，只能写待验代，不能发布。 */
public interface FeatureGenerationMapper {
    record Spec(String scope, String planId, UUID runId, String sourceSha, String definitionSha,
                String calculationSha, long cutoffMs, String offsetsSha, long watermark) {}
    record Entry(UUID generation, String state, boolean overdue, String manifestSha, Long expires) {}

    /** 只读当前授权，确认时在更新语句中再次核对。 */
    Long watermark(@Param("scope") String scope, @Param("plan") String plan);

    /** 同一运行只允许一个未失败代。 */
    int claim(@Param("s") Spec spec, @Param("generation") UUID generation);

    /** 全部输入一致才允许重放。 */
    Entry current(Spec spec);

    /** 只确认本次独占的代号。 */
    int finish(@Param("s") Spec spec, @Param("generation") UUID generation,
               @Param("digest") String digest, @Param("expires") long expires);

    /** 丢失回执后仅释放已过期且尚未封存的尝试。 */
    int abandon(@Param("scope") String scope, @Param("generation") UUID generation);
}
