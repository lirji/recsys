package com.recsys.recengine.persistence.mapper.primary;

import com.recsys.common.personal.PersonalIdentity;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 本人交付专用主库。所有检索都从当前已验证的范围、来源、主体及内部用户开始。 */
public interface PersonalDeliveryMapper {
    record Owner(PersonalIdentity person,long userId) {}
    record Policy(String version,String traffic,int ratio,int durationMs,long ttlMs,boolean allowSearch,boolean revoked) {}
    record Start(Owner owner,String operation,String delivery,String intent,String scene,int size,
                 String session,String device,String policy,String experiment) {}
    record Operation(String operationId,String deliveryId,String intent,String scene,int size,String sessionRef,
                     String device,String policyVersion,String experimentVersion,String state,long fence,boolean expired,
                     String bucket,String requested,String served,String reason,String artifact,Long preferenceVersion,
                     Long issuedMs,Long expiresMs,Integer slots) {}
    record Result(String deliveryId,long fence,String bucket,String requested,String served,String reason,String artifact,
                  long preferenceVersion,long issuedMs,long expiresMs,int slots) {}
    record SearchAttempt(String delivery,String lexical,String semantic,String image,String rerank,
                         Long revision,String digest,String vectorVersion,String imageVersion,String modelVersion) {}
    /** 与最终交付同时写入真实搜索分支，禁止未准入来源。 */
    int search(SearchAttempt search);
    /** 只记录最终交付中包含的物品。 */
    int searchRank(@Param("scope") String scope,@Param("id") String id,
                   @Param("row") com.recsys.recall.SearchFusion.Candidate row);
    record SessionUsage(String deliveryId,String policy,long generation,String outcome) {}
    /** 与交付槽位一起冻结本次会话增益口径。 */
    int usage(SessionUsage usage);
    /** 只允许既定策略、实验与清单同时匹配的隔离交付。 */
    boolean allowsObjectives(@Param("id") String delivery,@Param("sha") String manifest);
    /** 提交时重新核验开关，拒绝计算中已撤回的版本。 */
    int recordObjective(@Param("id") String delivery,@Param("sha") String manifest,@Param("status") String outcome);
    /** 只保留实际签发过的物品分解。 */
    int contribution(@Param("scope") String scope,@Param("id") String delivery,@Param("item") long item,
                     @Param("s") com.recsys.rank.MultiObjectivePolicy.Score score);
    record Entry(long itemId,int position,String exposureId,String receiptRef,String category,String contentSha,
                 String reasonRef,String reasonCode,String template) {}

    /** 对同一客户端只允许一份当前政策，旧版回查必须走原版本。 */
    Policy policy(@Param("p") PersonalIdentity person,@Param("version") String version);
    List<Long> allowed(@Param("p") PersonalIdentity person,@Param("ids") List<Long> ids);
    long now();
    int start(Start s);
    Operation operation(@Param("o") Owner o,@Param("id") String operation);
    Operation delivery(@Param("o") Owner o,@Param("id") String delivery);
    Operation proof(@Param("o") Owner o,@Param("exposure") String exposure,@Param("ref") String ref);
    List<Entry> items(@Param("scope") String scope,@Param("id") String delivery);
    /** 仅成功领到当前代次才在事务外执行推荐，完成时再核对租约。 */
    int claim(@Param("id") String id,@Param("fence") long fence);
    int release(@Param("id") String id,@Param("fence") long fence);
    int freeze(Result result);
    int slot(@Param("scope") String scope,@Param("id") String delivery,@Param("r") Entry entry);
    int audit(@Param("p") PersonalIdentity person,@Param("op") String operation,@Param("ref") String ref);
}
