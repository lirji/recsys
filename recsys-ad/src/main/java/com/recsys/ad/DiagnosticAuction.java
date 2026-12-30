package com.recsys.ad;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

/** 隔离单槽 CPC，单位固定为微元。不访问预算、频控或投放管线。 */
public final class DiagnosticAuction {
    private DiagnosticAuction() {}

    /** 只重放最高竞争者。平分保留原竞争者，返回零表示未中标。 */
    public static long winningPrice(long bid, double ctr, long rivalBid, double rivalCtr) {
        if (bid <= 0 || bid > 1_000_000_000_000L || rivalBid < 0 || rivalBid > 1_000_000_000_000L
                || !(ctr >= 0 && ctr <= 1 && rivalCtr >= 0 && rivalCtr <= 1))
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        if (bid * ctr <= rivalBid * rivalCtr) return 0;
        double[] bids = {bid, rivalBid};
        var result = AuctionGame.run(AuctionGame.Mechanism.GSP, bids,
                new double[]{ctr, rivalCtr}, bids, new double[]{1}, 0, 1);
        long price = Math.min(bid, (long) Math.ceil(result.perClickPrice()[0]));
        if (result.slot()[0] != 1 || price <= 0) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        return price;
    }
}
