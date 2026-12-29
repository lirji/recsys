package com.recsys.advertiser.persistence.mapper.primary;

import com.recsys.advertiser.AdvertiserRepository.AdRow;
import com.recsys.advertiser.dto.AdvertiserView;
import com.recsys.advertiser.dto.BidwordView;
import com.recsys.advertiser.dto.CreativeView;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 只对已授权广告主及其广告执行有界检索，不拉取未授权业务明细。 */
public interface AdvertiserSearchMapper {
    /** 广告主集合按分片拆开读取，调用方按数字 ID 归并。 */
    List<AdvertiserView> advertisers(@Param("ids") List<Long> ids, @Param("filter") Filter filter);

    /** 广告主是分片条件，翻页按快照中的本页成员读取。 */
    List<AdRow> ads(@Param("owner") long owner, @Param("ids") List<Long> ids, @Param("filter") Filter filter);

    /** 批量读取本页竞价词。 */
    List<BidwordView> words(@Param("ids") List<Long> ids);

    /** 批量读取本页创意。 */
    List<CreativeView> creatives(@Param("ids") List<Long> ids);

    record Filter(String query, Long id, String status, String review) {}
}
