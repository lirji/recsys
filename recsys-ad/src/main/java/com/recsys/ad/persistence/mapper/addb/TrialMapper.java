package com.recsys.ad.persistence.mapper.addb;

import com.recsys.ad.persistence.model.TrialRows.*;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 试验受理、首次分配和独立结果共用投放库，避免调用进程使用本机时钟。 */
public interface TrialMapper {
    long now();
    Policy policy(@Param("scope")String scope,@Param("trial")String trial);
    int enroll(Participant row);
    Participant participant(@Param("scope")String scope,@Param("trial")String trial,@Param("subject")String subject);
    int record(Opportunity row);
    Opportunity find(@Param("scope")String scope,@Param("id")String id);
    int accept(Outcome row);
    Outcome observation(@Param("scope")String scope,@Param("source")String source,@Param("id")String id);
    /** 交付事务中登记活动。此接口不生成资格、价格或凭证。 */
    int activity(@Param("row")Opportunity row,@Param("kind")String kind,@Param("amount")long amount,@Param("at")long at);
    List<Unit> units(@Param("scope")String scope,@Param("trial")String trial);
}
