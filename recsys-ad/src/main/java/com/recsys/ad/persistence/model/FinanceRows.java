package com.recsys.ad.persistence.model;

/** 投放库和渠道替身之间只传不可变编号及核准条件，所有金额为微元。 */
public final class FinanceRows {
    private FinanceRows() {}
    public record Key(String scope,long advertiserId) {}
    public record Account(String scope,long advertiserId,int firstDay,Integer closedDay,long version,long posted,
                          long held,long refunding,long incoming,boolean creating,boolean dispatching,boolean delivering) {
        /** 未决退款与广告预占均不允许再次消费。 */
        public long available() {return posted-held-refunding;}
        public Key key() {return new Key(scope,advertiserId);}
    }
    public record Command(String scope,long advertiserId,String commandId,String intent,String actor,String action,
                          long amount,String original,String reason,long expectedVersion,String conditionSha,
                          String target,String state,long submittedMs,long updatedMs) {
        public Key key() {return new Key(scope,advertiserId);}
    }
    public record Channel(String scope,long advertiserId,String commandId,String action,long amount,String conditionSha,
                          boolean success,String proof,long atMs) {}
    public record Posting(String scope,long advertiserId,String entryId,String kind,long amount,String debit,String credit,
                          String original,String proof,int dayId,long atMs,long version) {}
    public record Movement(String scope,long advertiserId,long version,String ref,String kind,long posted,long held,
                           long refunding,long incoming,int dayId,long atMs) {}
    public record Period(String scope,long advertiserId,int dayId,long opening,long inflow,long outflow,long closing,
                         long difference,long unmatched,String state,String proof,long checkedMs) {}
    public record Totals(long inflow,long outflow,long movement,long balanceGap,long unmatched) {}
    public record DayEnd(long advertiserId,int dayId) {}
    public record Pending(long advertiserId,String commandId) {}
}
