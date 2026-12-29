package com.recsys.offline.persistence.mapper.dataset;

import org.apache.ibatis.annotations.Param;

/** 数据集和索引必须在同一发布范围下按实体关联后计数，避免孤儿向量虚增覆盖。 */
public interface ReleaseCoverageMapper {
    record Dataset(long movies, long expectedMovies, long ratings, long expectedRatings, long users, long positiveUsers) {}
    record Vectors(long items, long users) {}
    record Recall(long tower, long mind, long graphItems, long graphUsers, long codes) {}

    Dataset dataset(@Param("id") String id, @Param("cutoff") long cutoff);
    Vectors vectors(@Param("id") String id, @Param("cutoff") long cutoff,
                    @Param("scope") String scope, @Param("version") String version);
    Recall recall(@Param("id") String id, @Param("scope") String scope, @Param("version") String version);
}
