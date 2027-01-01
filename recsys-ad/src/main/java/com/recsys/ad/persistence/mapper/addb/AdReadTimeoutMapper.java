package com.recsys.ad.persistence.mapper.addb;

import org.apache.ibatis.annotations.Param;

/** 广告投放专用读事务。仅对当前连接的本次事务收紧时限。 */
public interface AdReadTimeoutMapper {
    /** 时限由候选剩余预算折算，单位毫秒。 */
    String timeout(@Param("ms") long ms);
}
