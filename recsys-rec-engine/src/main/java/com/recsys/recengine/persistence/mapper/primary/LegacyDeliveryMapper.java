package com.recsys.recengine.persistence.mapper.primary;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.web.DeliveryEnvelope;
import com.recsys.platform.web.DeliveryProjection;
import org.apache.ibatis.annotations.Param;

/** 本地交付表。事务外投递不得占用数据库锁。 */
public interface LegacyDeliveryMapper {
    /** 取出唯一绑定来源，在交接事务内与停写互斥。 */
    String binding(@Param("scope") String scope,@Param("active") boolean active);
    /** 记录原事件号和交付批次，绝不覆盖同号数据。 */
    int batch(@Param("b") LegacyDelivery batch,@Param("e") DeliveryEnvelope envelope);
    /** 以原顺序写入曝光快照。 */
    int exposures(LegacyDelivery batch);
    /** 只按完整归属查找，可区分合法空分桶与未交付。 */
    DeliveryProjection proof(LegacyDelivery.Query query);
    record Claim(String scope,String eventId,String deliveryId,String digest,String payload,long fence,int attempts) {
        @Override public String toString(){ return "Claim[eventId="+eventId+",fence="+fence+"]"; }
    }
    /** 采用数据库时间，服务进程不得自填历史曝光。 */
    long now();
    /** 建立发送义务。 */
    int enqueue(LegacyDelivery batch);
    /** 领取可重试记录或接替过期租约。 */
    Claim claim(String scope);
    /** 达到上限后崩溃的租约也要进入可观测暂停。 */
    int pauseExpired(String scope);
    /** 仅当前持有者可以提交结果。 */
    int finish(@Param("c") Claim claim,@Param("state") String state,@Param("reason") String reason);
    /** 按原事件号和令牌恢复暂停义务。 */
    int resume(@Param("scope") String scope,@Param("eventId") String eventId,@Param("fence") long fence);
}
