package com.recsys.common.ad.pilot;

import com.recsys.common.personal.PersonalIdentity;

import java.util.List;
import java.util.UUID;

/** 新的隔离交付契约。浏览器不提交用户、广告、时间窗、分组、价格或候选。 */
public final class PilotDelivery {
    private PilotDelivery() {}
    public enum Kind { VISIBLE, CLICK, RELEASE }
    public enum Status { PREPARED, ORGANIC, HELD, CHARGED, RELEASED }
    public record Request(String placement,String scene,int size,UUID contextRef) {}
    public record Context(List<Long> items,long expiresMs) {
        public Context {items=List.copyOf(items);}
    }
    public record ReceiptRequest(UUID qualificationRef,Kind kind,int position,int ratioBps,
                                 int continuousMs,boolean hidden) {}
    public record Slot(int position,String itemId,boolean sponsored,String title) {}
    public record Delivery(UUID operationId,UUID contextRef,Status status,List<Slot> slots,
                           UUID qualificationRef,Long issuedMs,Long expiresMs,boolean visible,
                           Integer minRatioBps,Integer minDurationMs) {
        public Delivery {slots=List.copyOf(slots);}
    }
    public record Receipt(UUID commandId,UUID qualificationRef,Kind kind,boolean accepted,Status status,
                          String settlementRef,long acceptedMs) {}
    public interface Owner {
        /** 只接受引擎核实过的自然上下文，在同一事务最终签发并预占。 */
        Delivery issue(PersonalIdentity actor,UUID command,Request request,Context context);
        /** 回查不会重新拍卖。 */
        Delivery operation(PersonalIdentity actor,UUID command);
        /** 可见、点击和未使用释放三种命令共用主体绑定和原号幂等。 */
        Receipt receive(PersonalIdentity actor,UUID command,ReceiptRequest request);
        /** 回查原受理状态，同时携带最新结清状态。 */
        Receipt receipt(PersonalIdentity actor,UUID command);
    }
}
