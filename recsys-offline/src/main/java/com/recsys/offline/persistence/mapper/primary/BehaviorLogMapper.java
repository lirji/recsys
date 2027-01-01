package com.recsys.offline.persistence.mapper.primary;

import com.recsys.offline.persistence.model.BehaviorLogRow;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 目标库页写入及检查点边界。所有变更依赖同一个短事务。 */
public interface BehaviorLogMapper {
    record Checkpoint(String sourceId, String sourceFingerprint, long epoch, long upperId, long cursorId,
                      String runId, String owner, long attempt, String state, long pages, long scanned, long copied,
                      long repaired, Long conflictId, long lastComplete, long elapsedMs) { }
    record Page(long scanned, long copied, long repaired, Long lastId, Long conflictId) { }

    /** 首次安装与领取之间互斥，页提交使用行锁。 */
    void lock();
    /** 仅原有显式全量入口可用。 */
    void truncate();
    /** 同源续跑保留游标、轮次和上界。 */
    int claim(@Param("source") String source, @Param("fingerprint") String fingerprint,
              @Param("owner") String owner, @Param("upper") long upper, @Param("full") boolean full);
    /** 当前进度供日志及续跑使用。 */
    Checkpoint checkpoint();
    /** 在任何页效果之前锁定并校验租约。 */
    boolean owns(@Param("c") Checkpoint checkpoint);
    /** 本库直接集合写入，异库使用已关闭源会话的一页数据。 */
    Page copyPage(@Param("c") Checkpoint checkpoint, @Param("rows") List<BehaviorLogRow> rows);
    /** 写入统计与游标，也可在冲突时持久暂停。 */
    int advance(@Param("c") Checkpoint checkpoint, @Param("page") Page page, @Param("complete") boolean complete);
    /** 主动释放只允许当前持有人执行，不干扰接管者。 */
    int release(@Param("c") Checkpoint checkpoint);
}
