package com.recsys.offline.persistence.mapper.source;

import com.recsys.offline.persistence.model.BehaviorLogRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 仅由跨库源会话加载，不进入主源Mapper扫描。 */
public interface BehaviorCopySourceMapper {
    /** 物理身份与上界通过同一条语句读取。 */
    record Snapshot(String fingerprint, long upperId, boolean invalid) { }
    /** 不把数据库连接信息暴露到日志。 */
    Snapshot snapshot();
    /** 游标和上界仅适用于单轮扫描。 */
    List<BehaviorLogRow> page(@Param("after") long after, @Param("upper") long upper);
}
