package com.recsys.ad.persistence.mapper.addb;

import com.recsys.ad.persistence.model.CampaignProjectionRows.*;
import com.recsys.ad.persistence.model.FinanceRows.Key;
import org.apache.ibatis.annotations.Param;

/** 账户行之后按账户日、计划日、组日的顺序获取预算和执行增量。 */
public interface CampaignProjectionMapper {
    Book latest(Key row);
    Book version(@Param("k") Key k,@Param("version") long version);
    int save(Book row);
    AdVersion ad(@Param("adId") long adId,@Param("source") String source);
    Bucket lock(Bucket row);
    int add(Bucket row);
    int apply(Bucket row);
}
