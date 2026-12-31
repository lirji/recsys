package com.recsys.offline.persistence.mapper.jobs;

import org.apache.ibatis.annotations.Param;
import java.util.UUID;

/** 投影端只读来源授权，只能写待验代，不能发布。 */
public interface FeatureGenerationMapper {
    record Spec(String scope, String planId, UUID runId, String sourceSha, String definitionSha,
                String calculationSha, long cutoffMs, String offsetsSha, long watermark) {}
    record Entry(UUID generation, String state, boolean overdue, String manifestSha, Long expires) {}

    record Base(String manifestSha, long expires, String calculationSha) {}

    /** 只承认同范围、同批数据、同截点和同定义的更早成功版本。 */
    Base base(@Param("scope") String scope, @Param("generation") UUID generation,
              @Param("dataset") String dataset, @Param("revision") int revision, @Param("cutoff") long cutoff,
              @Param("watermark") long watermark, @Param("definition") String definition);

    record Revision(long sourceRevision, String entity, long entityRef, long eventMs, long availableMs,
                    String datasetId, Integer halfStars) {}

    /** 固定上界，按修订号翻页，取不到完整记录时调用方拒绝生成。 */
    java.util.List<Revision> revisions(@Param("scope") String scope, @Param("after") long after,
                                      @Param("until") long until);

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
