package com.recsys.offline.persistence.mapper.dataset;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 专用派生库分批追加，清单与所有索引均通过后才可读。 */
public interface DatasetRecallMapper {
    record Header(String bundle, String scope, String dataset, String model) {}
    record Vector(long id, String embedding) {}
    record Code(long id, int c0, int c1, int c2) {}
    record Counts(int tower, int mind, int graphUser, int graphItem, int codes) {}
    /** 已存在的版本只允许按相同摘要续建。 */
    int start(Header header);
    /** 读回同一来源的完整行数，其他包返回空。 */
    Counts counts(Header header);
    /** 每个集合的写入目标固定，不接受外部表名。 */
    int tower(@Param("bundle") String bundle, @Param("rows") List<Vector> rows);
    int mind(@Param("bundle") String bundle, @Param("rows") List<Vector> rows);
    int graphItem(@Param("bundle") String bundle, @Param("rows") List<Vector> rows);
    int graphUser(@Param("bundle") String bundle, @Param("rows") List<Vector> rows);
    int codes(@Param("bundle") String bundle, @Param("rows") List<Code> rows);
    /** 相同版本的并发重放不得覆盖既有发布时间。 */
    int publish(Header header);
    boolean published(Header header);
}
