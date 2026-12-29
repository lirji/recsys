package com.recsys.behavior.persistence.mapper.primary;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.web.DeliveryEnvelope;
import com.recsys.platform.web.DeliveryProjection;
import org.apache.ibatis.annotations.Param;

/** 本地交付表。事务外投递不得占用数据库锁。 */
public interface LegacyInboxMapper {
    /** 取出唯一绑定来源，在交接事务内与停写互斥。 */
    String binding(@Param("scope") String scope,@Param("active") boolean active);
    /** 记录原事件号和交付批次，绝不覆盖同号数据。 */
    int batch(@Param("b") LegacyDelivery batch,@Param("e") DeliveryEnvelope envelope);
    /** 以原顺序写入曝光快照。 */
    int exposures(LegacyDelivery batch);
    /** 只按完整归属查找，可区分合法空分桶与未交付。 */
    DeliveryProjection proof(LegacyDelivery.Query query);
    /** 精确核对重复投递。 */
    String digest(LegacyDelivery batch);
    /** 将本批曝光投影至兼容明细，不产生有效点击或可见回执。 */
    int project(LegacyDelivery batch);
    /** 实际排序证据随曝光一起提交。 */
    int evidence(@Param("b") LegacyDelivery batch,@Param("ids") java.util.List<String> ids);
}
