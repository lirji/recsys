package com.recsys.recall.persistence.mapper.derived;

import com.pgvector.PGvector;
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

    /** 近邻只允许 tower、mind、graph 三种物品向量。 */
    List<VectorMatch> nearest(@Param("bundle") String bundle, @Param("kind") String kind,
                              @Param("q") PGvector vector, @Param("limit") int limit);
    List<VectorMatch> scores(@Param("bundle") String bundle, @Param("q") PGvector vector,
                             @Param("ids") Collection<Long> ids);
    List<String> profile(@Param("bundle") String bundle, @Param("user") long user);
    List<SemanticCode> codes(@Param("bundle") String bundle, @Param("ids") Long[] ids);
    void candidates(@Param("bundle") String bundle, @Param("codes") Integer[] codes,
                    ResultHandler<SemanticCode> handler);
    /** 允许按三级、两级、一级前缀依次退回，不跨版本。 */
    List<Long> prefix(@Param("bundle") String bundle, @Param("c0") int c0,
                      @Param("c1") Integer c1, @Param("c2") Integer c2);
}
