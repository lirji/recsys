package com.recsys.common.ad.pilot;

import java.util.List;
import java.util.UUID;

/** 隔离财务契约。对外金额用六位小数字符串，账户号与广告主一一对应。 */
public final class PilotFinance {
    private PilotFinance() {}

    public enum Action { TOP_UP, REFUND, REVERSE, APPROVE, REJECT }
    public enum State { REVIEW, QUEUED, UNKNOWN, POSTED, DECLINED, REJECTED, APPLIED }
    public enum Role { MAKER, REVIEWER, READER }

    public record Operator(String principalHash,Role role) {}
    public record Request(Action action,long accountId,String amount,String currency,String originalRef,
                          long expectedVersion,String reasonCode,UUID targetCommandId,String conditionSha) {}
    public record Receipt(UUID commandId,Action action,String amount,String originalRef,String reasonCode,
                          long expectedVersion,String conditionSha,UUID targetCommandId,State state,
                          long submittedMs,long updatedMs,boolean mine) {}
    public record Balance(long accountId,String currency,String traffic,long version,String available,String held,
                          String posted,String refunding,String incoming,String closedThrough,
                          boolean creating,boolean dispatching,boolean delivering) {}
    public record Entry(String entryId,String kind,String amount,String debit,String credit,String originalRef,
                        String day,long atMs,long version) {}
    public record Statement(String day,String opening,String inflow,String outflow,String closing,
                            String difference,long unmatched,String state,long checkedMs) {}
    public record Page<T>(List<T> items,String nextCursor) {}
}
