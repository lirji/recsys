package com.recsys.ad.trade;

import com.recsys.common.ad.SponsoredAd;
import com.recsys.common.ad.pilot.CampaignBook.Charge;

import java.math.BigDecimal;
import java.util.List;

/** 只读精确报价边界，拒绝从展示浮点数反推原报价。试验评分不改变竞价。 */
public interface PilotAuction {
    record Quote(SponsoredAd ad,BigDecimal amount,String basisSha,String modelSha,Integer upliftPpm) {}

    /** 计费金额和可核查的原始报价依据一起冻结。 */
    static Quote freeze(SponsoredAd ad,BigDecimal amount,Object basis,String model,
                        com.recsys.ad.UpliftEstimate estimate) {
        Integer score=estimate==null?null:(int)Math.round(estimate.delta()*1_000_000d);
        return new Quote(ad,amount,PilotStore.digest(basis),model,score);
    }

    /** 仅受信配置可指定业务关键词、计费模式、底价和是否需要独立评分。 */
    List<Quote> candidates(long userId,String keyword,Charge charge,long floorMicros,boolean trial);
}
