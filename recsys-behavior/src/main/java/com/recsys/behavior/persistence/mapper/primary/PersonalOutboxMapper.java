package com.recsys.behavior.persistence.mapper.primary;

import org.apache.ibatis.annotations.Param;

/** 按来源、状态和代次隔离发送租约，结果未知保留原事件。 */
public interface PersonalOutboxMapper {
    record Lane(String scope,String traffic) {}
    record Claim(String eventId,String scope,String traffic,String aggregateId,String kind,String payload,
                 String digest,long fence,int attempts) {
        @Override public String toString() { return "PersonalEvent["+eventId+","+kind+"]"; }
    }

    /** 单语句从已提交队列领取最早到期的一行。 */
    Claim claim(Lane lane);
    /** 已耗尽预算的过期租约不再进入自动重试。 */
    int exhaust(Lane lane);
    /** 只允许有效租约标记已发布、延迟重试或暂停。 */
    int finish(@Param("row") Claim row,@Param("state") String state);
}
