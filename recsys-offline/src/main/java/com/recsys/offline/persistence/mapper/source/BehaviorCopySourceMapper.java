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
    /** 仅允许身份可辨、未被行权限裁剪的有界输入。 */
    boolean eligible();
    /** 固定源端可见性截止点。 */
    String snapshotId();
    /** 独立于分页提取的全列及分组统计。 */
    String summary();
    /** 通过快照主键复读当前版本，拒绝已删除或已修改的行。 */
    List<BehaviorLogRow> byIds(@Param("ids") List<Long> ids);
}
