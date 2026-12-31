package com.recsys.recall.persistence.mapper.derived;

import com.pgvector.PGvector;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.recall.persistence.model.VectorMatch;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/** 只访问派生库的已发布版本。所有查询在同一语句内校验版本可见性。 */
public interface PublishedVectorMapper {
    /** 引擎就绪前核对版本、范围、数据来源与用户和物品两侧。 */
    boolean ready(@Param("v") VectorRevision revision);
    /** 冷启动与长期画像使用同一个资料版本。 */
    int hasProfile(@Param("v") VectorRevision revision, @Param("user") long user);
    /** 用户无画像时不能让 NULL 距离产生任意一组候选。 */
    List<VectorMatch> byUser(@Param("v") VectorRevision revision, @Param("user") long user, @Param("limit") int limit);
    /** 只对本实例绑定的文本编码空间执行检索。 */
    List<VectorMatch> byQuery(@Param("v") VectorRevision revision, @Param("query") PGvector query, @Param("limit") int limit);
    record Weight(long item, double weight) {}

    /** 近期兴趣只与当前发布版本内的物品和长期画像合并。 */
    String blend(@Param("v") VectorRevision revision, @Param("user") long user,
                 @Param("weights") List<Weight> weights);

    /** 搜索打分复用本次召回向量，不再读取行为。 */
    List<VectorMatch> requestAffinity(@Param("v") VectorRevision revision, @Param("query") PGvector query,
                                      @Param("ids") Collection<Long> ids);

    /** 个性化重排只计算本批候选。 */
    List<VectorMatch> affinity(@Param("v") VectorRevision revision, @Param("user") long user, @Param("ids") Collection<Long> ids);
    /** 仅用于当前候选集的多样性重排。 */
    List<Row> items(@Param("v") VectorRevision revision, @Param("ids") Collection<Long> ids);
    record Row(long itemId, String embedding) {}
}
