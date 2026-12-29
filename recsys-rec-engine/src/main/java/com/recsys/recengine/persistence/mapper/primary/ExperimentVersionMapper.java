package com.recsys.recengine.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 实验版本与回执只读写主库，锁和 CAS 在同一事务内完成。 */
public interface ExperimentVersionMapper {
    /** 敏感读取返回前留存审计。 */
    int audit(@Param("scope")String scope,@Param("actor")String actor,@Param("operation")String operation,@Param("resource")String resource);
    record Entry(String version,long revision,String payload,String digest,boolean writable) {}
    record Metadata(String version,long effectiveAt) {}
    record Receipt(String commandId,String state,String version) {}
    record History(String actor,String intent,String state,String version) {}
    record Version(String scope,String version,long revision,String payload,String digest,String snapshot,
                   String parent,String rollback,String commandId) {}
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
