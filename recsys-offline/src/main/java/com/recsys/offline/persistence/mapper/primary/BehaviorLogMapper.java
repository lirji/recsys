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
    /** 限定 DDL 和发布锁等待，避免长时间排队。 */
    String budget();
    /** 已就绪的表不重复执行阻塞读者的 ALTER。 */
    boolean ready();
    /** 校验历史绑定、依赖、写权限和单事务发布容量。 */
    boolean eligible();
    /** 检测是否接入了特征修订账。 */
    boolean hasRevisions();
    /** 仅连续且已授权的修订能取得可发布水位。 */
    String watermarks();
    /** 统一核对读表、暂存及旧版。 */
    String summary(@Param("run") String run, @Param("previous") boolean previous);
    /** 持久化快照边界，未成功切换的运行不得作为恢复依据。 */
    int beginBuild(@Param("c") Checkpoint checkpoint, @Param("snapshot") String snapshot,
                   @Param("old") String old, @Param("expected") String expected, @Param("marks") String marks);
    /** 追加本次快照的一页。 */
    int stage(@Param("c") Checkpoint checkpoint, @Param("rows") List<BehaviorLogRow> rows);
    /** 暂存期间只延长租约，不推进已发布的行为游标。 */
    int renew(@Param("c") Checkpoint checkpoint);
    /** 重新从持久化暂存中读取，以便逐键核对最新源。 */
    List<BehaviorLogRow> staged(@Param("run") String run, @Param("after") long after);
    /** 序列化最终替换，保留读者。 */
    void lockPublication();
    /** 原表依赖原地保留，先备份旧行。 */
    int backup(@Param("run") String run);
    /** 仅在发布事务中替换旧行，保留 MVCC 可见性。 */
    int removeOld();
    /** 只使用已核对的运行号。 */
    int publish(@Param("run") String run);
    /** 在同一事务封存摘要和发布时间。 */
    int seal(@Param("run") String run, @Param("old") String old,
             @Param("expected") String expected, @Param("marks") String marks);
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
