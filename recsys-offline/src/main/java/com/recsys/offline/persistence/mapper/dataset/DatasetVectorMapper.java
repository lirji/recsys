package com.recsys.offline.persistence.mapper.dataset;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 只读已发布样本，向量空间以独立库隔离。 */
public interface DatasetVectorMapper {
    record Release(String version, String datasetId, String scope, long cutoff) {}
    record Counts(int movies, int items, int eligible, int users, boolean published) {}

    /** 独占当前库的计费作业，连接释放即解锁。 */
    boolean lockCatalog();

    /** 同一物理索引只接受相同版本续写。 */
    int start(Release release);
    /** 已经完成的物品不重新推理。 */
    List<DatasetMapper.Movie> missing(@Param("version") String version, @Param("limit") int limit);
    record Input(long item, String vector) {}
    /** 一页一次提交。已有的行保留创建时刻，未通过校验的整页不写。 */
    int append(@Param("version") String version, @Param("rows") List<Input> rows);
    /** 统计分母和实际覆盖。 */
    Counts counts(String version);
    /** 用户向量仅在物品齐备后生成。 */
    int profiles(String version);
    /** 校验两个分区后在同一事务发布。 */
    int publish(String version);
    /** 只读指定已发布版本的同空间近邻。 */
    List<Long> nearest(@Param("version") String version, @Param("user") long user, @Param("limit") int limit);
}
