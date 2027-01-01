package com.recsys.ad.persistence.mapper.addb;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 新通道仅使用投放库已批准的本地目录副本，不穿透到广告主分片。 */
public interface AdCandidateMapper {
    record Row(long adId,long itemId,long advertiserId,long wordId,String keyword,double bid,double quality) {}
    List<Row> words(@Param("terms") List<String> terms,@Param("limit") int limit);
    List<Row> details(@Param("ids") Long[] ids,@Param("limit") int limit);
}
