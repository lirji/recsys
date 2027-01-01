package com.recsys.recengine.persistence.mapper.primary;

import com.recsys.platform.security.CommandWindow;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 实验版本与回执只读写主库，锁和 CAS 在同一事务内完成。 */
public interface ExperimentVersionMapper {
    /** 按当前主体和资源过滤后再分页，只读取命令摘要。 */
    List<CommandWindow.Row> recent(@Param("scope") String scope,
        @Param("actor") String actor, @Param("w") CommandWindow window);
    /** 敏感读取返回前留存审计。 */
    int audit(@Param("scope")String scope,@Param("actor")String actor,@Param("operation")String operation,@Param("resource")String resource);
    /** 审批由独立风控方提供，写事务锁住审批直至头指针更新。 */
    String guard(@Param("scope") String scope,@Param("baseline") String baseline,@Param("lock") boolean lock);
    record Entry(String version,long revision,String payload,String digest,boolean writable) {}
    record Metadata(String version,long effectiveAt) {}
    record Receipt(String commandId,String state,String version) {}
    record History(String actor,String intent,String state,String version) {}
    record Version(String scope,String version,long revision,String payload,String digest,String snapshot,
                   String parent,String rollback,String commandId) {}
    record RankProof(String probe, String artifact) {}
    /** 不记候选、分数、路径和用户。非 READY 也要覆盖本进程旧的可用状态。 */
    int recordProbe(@Param("scope") String scope, @Param("instance") String instance, @Param("boot") String boot,
                    @Param("version") String version, @Param("status") String status, @Param("proof") RankProof proof);
    /** 当前批次中每个实例恰有一个有效进程，且版本、探针和模型全部相同。 */
    boolean ready(@Param("scope") String scope, @Param("version") String version, @Param("proof") RankProof proof);
    /** 与发布指针在相同事务中冻结，回退同样核对原始绑定。 */
    int bindRank(@Param("scope") String scope, @Param("version") String version, @Param("proof") RankProof proof);
    /** 仅取当前范围内指定实验版本的准入依据。 */
    RankProof rankProof(@Param("scope") String scope, @Param("version") String version);
    record Member(String instance, boolean expected, boolean loaded, String version, String probe,
                  String artifact, Long observedMs, Long lastSuccessMs, String target, String reason) {}
    /** 以数据库时钟为准，禁止未来时刻推断。 */
    long databaseTime();
    /** 返回指定时点本范围的全部期望及额外实例，不含原始特征、探针身份或目录。 */
    List<Member> members(@Param("scope") String scope, @Param("at") long at);
    /** 单独锁头。等待中的 JOIN 语句可能看不到前一事务刚创建的版本。 */
    String lockHead(@Param("scope")String scope);
    /** 在锁已获得后的新语句快照中获取完整版本。 */
    Entry current(@Param("scope")String scope);
    /** 按历史版本读取完整有序参数。 */
    Entry version(@Param("scope")String scope,@Param("version")String version);
    /** 只展示最近 200 个可选版本。 */
    List<Metadata> history(@Param("scope")String scope);
    /** 按原号核对意图。 */
    History receipt(@Param("scope")String scope,@Param("id")String id);
    /** 只追加，禁止覆盖历史。 */
    int append(@Param("v")Version v);
    /** 首版默认封写。 */
    int init(@Param("v")Version v);
    /** 条件推进唯一版本权威。 */
    int advance(@Param("v")Version v);
    /** 与业务事实一起记录审计。 */
    int finish(@Param("scope")String scope,@Param("actor")String actor,@Param("intent")String intent,
               @Param("action")String action,@Param("expected")String expected,
               @Param("previous")String previous,@Param("r")Receipt r);
    /** 同进程串行观测，数据库时钟作为证明边界。 */
    int observe(@Param("scope")String scope,@Param("instance")String instance,@Param("boot")String boot,@Param("version")String version);
}
