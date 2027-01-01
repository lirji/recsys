package com.recsys.ad.persistence.mapper.addb;

import com.recsys.common.ad.SponsoredAd;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 广告事件库访问；单次曝光页的批次作为一个SQL执行，保持PG整批失败回滚。 */
public interface AdEventMapper {
    /** 保存本页最终展示广告，默认创意ID转为SQL NULL。 */
    int insertImpressions(@Param("requestId") String requestId, @Param("query") String query,
                          @Param("userId") long userId, @Param("ads") List<SponsoredAd> ads, @Param("bucket") String bucket);
    /** 读取原曝光计费额，缺失或NULL由调用者保持无归因结果。 */
    Double chargedPrice(@Param("requestId") String requestId, @Param("adId") long adId);
    /** 反馈只记录事实，不在这里引入计费或去重语义。 */
    int insertFeedback(@Param("requestId") String requestId, @Param("adId") long adId,
                       @Param("userId") long userId, @Param("event") String event);

    /** 仅消费已核准的历史最终位，明确原预算日和整数分，不依赖当前广告目录。 */
    record Legacy(String requestId,long adId,long advertiserId,long userId,String charge,long cents,String day) {}

    /** 尚未安装隔离清单的宿主显式拒绝历史收费。 */
    boolean legacyReady();

    /** 锁住原资格，按提交后的最新快照检查该次反馈是否已有凭据。 */
    Legacy lockVerified(@Param("requestId") String requestId,@Param("adId") long adId,@Param("userId") long userId);

    /** 原受理凭据在资格过期后仍可查。 */
    Long accepted(@Param("q") Legacy q,@Param("kind") String kind);

    /** 仅未过期且没有历史同类反馈时写新行；旧账不明时拒绝自动补写。 */
    Long feedback(@Param("q") Legacy q,@Param("kind") String kind);

    /** 以资格与反馈类型唯一受理，事件外键保留逐笔回查能力。 */
    int accept(@Param("q") Legacy q,@Param("kind") String kind,@Param("id") long id,@Param("spent") long spent);

    /** 原预算日累计来自不可变的受理凭据，允许丢失缓存后重建。 */
    long projectedCents(@Param("q") Legacy q);
}
