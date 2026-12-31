package com.recsys.recall.persistence.mapper.derived;

import com.pgvector.PGvector;
import com.recsys.recall.persistence.model.BeamMatch;
import com.recsys.recall.persistence.model.SemanticCode;
import com.recsys.recall.persistence.model.VectorMatch;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.session.ResultHandler;

import java.util.Collection;
import java.util.List;

/** 四路查询均以配置清单摘要为边界；物理库仅有一个版本以保证近邻索引召回率。 */
public interface PublishedRecallMapper {
    /** 返回配套 R9 版本。未发布、范围或训练集不符返回空。 */
    String version(@Param("bundle") String bundle, @Param("scope") String scope, @Param("dataset") String dataset);

    /** 只取当前发布中靠前的少量物品，不读用户画像。 */
    List<String> sampleVectors(@Param("bundle") String bundle, @Param("kind") String kind);

    /** 取少量实际路径做语义码逆查。 */
    List<SemanticCode> sampleCodes(@Param("bundle") String bundle);

    /** 近邻只允许 tower、mind、graph 三种物品向量。 */
    List<VectorMatch> nearest(@Param("bundle") String bundle, @Param("kind") String kind,
                              @Param("q") PGvector vector, @Param("limit") int limit);

    /** 每个兴趣独立截断，按兴趣次序返回，保留不同兴趣命中的相同物品。 */
    List<VectorMatch> nearestMindBatch(@Param("bundle") String bundle, @Param("vectors") List<PGvector> vectors,
                                       @Param("limit") int limit);

    List<VectorMatch> scores(@Param("bundle") String bundle, @Param("q") PGvector vector,
                             @Param("ids") Collection<Long> ids);
    List<String> profile(@Param("bundle") String bundle, @Param("user") long user);
    List<SemanticCode> codes(@Param("bundle") String bundle, @Param("ids") Long[] ids);
    void candidates(@Param("bundle") String bundle, @Param("codes") Integer[] codes,
                    ResultHandler<SemanticCode> handler);
    /** 允许按三级、两级、一级前缀依次退回，不跨版本。 */
    List<Long> prefix(@Param("bundle") String bundle, @Param("c0") int c0,
                      @Param("c1") Integer c1, @Param("c2") Integer c2);

    /** 显式命名每级码，确保 MyBatis 为每条路径分别绑定参数。 */
    record Prefix(int c0, int c1, int c2) {}

    /** 每条生成路径只取最长非空前缀的前 20 个物品。 */
    List<BeamMatch> prefixBatch(@Param("bundle") String bundle, @Param("beams") List<Prefix> beams);
}
