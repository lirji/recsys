package com.recsys.proto.pilot;

import com.recsys.common.ad.pilot.*;
import com.recsys.common.ad.pilot.PilotFinance.Page;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.proto.pilot.v1.*;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.recsys.proto.pilot.PilotWire.*;

/** 只调用固定投放端点，原始命令号跨进程保留。超时一律返回结果未知，不自动重试写。 */
public final class PilotClient implements PilotDelivery.Owner,CampaignBook.Publisher,PilotConversions.Inbox {
    private final String scope;
    private final Supplier<PilotTradeGrpc.PilotTradeBlockingStub> transport;

    /** 传输工厂须保留全局 SERVICE 令牌和已有 deadline。 */
    public PilotClient(String scope,Supplier<PilotTradeGrpc.PilotTradeBlockingStub> transport) {
        if(!scope.matches("[a-zA-Z0-9_-]{1,48}")) throw new IllegalArgumentException("试点范围无效");
        this.scope=scope;
        this.transport=Objects.requireNonNull(transport);
    }

    private PilotTradeGrpc.PilotTradeBlockingStub stub() {
        var client=transport.get();
        var prior=client.getCallOptions().getDeadline();
        var cap=io.grpc.Deadline.after(4,TimeUnit.SECONDS);
        return client.withDeadline(prior==null?cap:prior.minimum(cap));
    }

    private static <T> T call(Supplier<T> action) {
        try {return action.get();}
        catch(StatusRuntimeException failure) {
            throw new PublicErrorException(switch(failure.getStatus().getCode()) {
                case NOT_FOUND -> ErrorCode.NOT_FOUND;
                case PERMISSION_DENIED -> ErrorCode.FORBIDDEN;
                case INVALID_ARGUMENT -> ErrorCode.BAD_REQUEST;
                case ABORTED,ALREADY_EXISTS -> ErrorCode.CONFLICT;
                default -> ErrorCode.SERVICE_UNAVAILABLE;
            });
        } catch(IllegalArgumentException | NullPointerException invalid) {
            throw new PublicErrorException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    private static <T> T bound(boolean ok,T result) {
        if(!ok) throw new PublicErrorException(ErrorCode.SERVICE_UNAVAILABLE);
        return result;
    }

    /** 只按当前受权上下文请求最终广告位。 */
    @Override public PilotDelivery.Delivery issue(PersonalIdentity actor,UUID id,PilotDelivery.Request r,PilotDelivery.Context context) {
        var v=call(()->decode(stub().issue(DeliveryCall.newBuilder().setScope(scope).setActor(encode(actor))
                .setCommandId(id.toString()).setRequest(encode(r)).setContext(encode(context)).build())));
        return bound(id.equals(v.operationId()) && r.contextRef().equals(v.contextRef()),v);
    }

    /** 请求原操作，不重拍。 */
    @Override public PilotDelivery.Delivery operation(PersonalIdentity actor,UUID id) {
        var v=call(()->decode(stub().operation(DeliveryKey.newBuilder().setScope(scope).setActor(encode(actor))
                .setCommandId(id.toString()).build())));
        return bound(id.equals(v.operationId()),v);
    }

    /** 原始可见或点击证据不经过本地金额计算。 */
    @Override public PilotDelivery.Receipt receive(PersonalIdentity actor,UUID id,PilotDelivery.ReceiptRequest r) {
        var v=call(()->decode(stub().receive(ProofCall.newBuilder().setScope(scope).setActor(encode(actor))
                .setCommandId(id.toString()).setRequest(encode(r)).build())));
        return bound(id.equals(v.commandId()) && r.qualificationRef().equals(v.qualificationRef()) && r.kind()==v.kind(),v);
    }

    /** 原号查询回执。 */
    @Override public PilotDelivery.Receipt receipt(PersonalIdentity actor,UUID id) {
        var v=call(()->decode(stub().receipt(DeliveryKey.newBuilder().setScope(scope).setActor(encode(actor))
                .setCommandId(id.toString()).build())));
        return bound(id.equals(v.commandId()),v);
    }

    /** 直接发布持久化的原始字节。 */
    @Override public CampaignBook.Confirmation publish(CampaignBook.PublisherMessage message) {
        bound(scope.equals(message.scope()),message);
        var v=call(()->decode(stub().publish(encode(message))));
        return bound(v.advertiserId()==message.advertiserId() && message.version()==v.version()
                && message.commandId().equals(v.commandId()) && message.digest().equals(v.digest()),v);
    }

    /** 接收服务端结果，来源由证书解析。 */
    @Override public PilotConversions.Receipt receive(PilotConversions.Client peer,UUID id,PilotConversions.Request r) {
        var v=call(()->decode(stub().submitResult(ResultCall.newBuilder().setScope(scope).setPeer(encode(peer))
                .setEventId(id.toString()).setRequest(encode(r)).build())));
        return bound(id.equals(v.eventId()),v);
    }

    /** 受权来源查询自身业务事件。 */
    @Override public PilotConversions.Receipt query(PilotConversions.Client peer,UUID id) {
        var v=call(()->decode(stub().queryResult(ResultKey.newBuilder().setScope(scope).setPeer(encode(peer))
                .setEventId(id.toString()).build())));
        return bound(id.equals(v.eventId()),v);
    }

    /** 提交成熟的独立结果。 */
    @Override public void observe(PilotConversions.Client peer,UUID id,PilotConversions.Outcome row) {
        call(()->stub().recordOutcome(OutcomeCall.newBuilder().setScope(scope).setPeer(encode(peer))
                .setEventId(id.toString()).setRequest(encode(row)).build()));
    }

    /** 提交经办或复核命令，角色须由管理服务实时计算。 */
    public PilotFinance.Receipt submit(long owner,PilotFinance.Operator op,UUID id,PilotFinance.Request r) {
        var v=call(()->decode(stub().submitFunds(FundCall.newBuilder().setScope(scope).setAdvertiserId(owner)
                .setCommandId(id.toString()).setRequest(encode(r)).setOperator(encode(op)).build())));
        return bound(v.commandId().equals(id) && v.action()==r.action(),v);
    }

    /** 受权资金回查。 */
    public PilotFinance.Receipt get(long owner,PilotFinance.Operator op,UUID id) {
        var v=call(()->decode(stub().getFunds(FundKey.newBuilder().setScope(scope).setAdvertiserId(owner)
                .setCommandId(id.toString()).setOperator(encode(op)).build())));
        return bound(v.commandId().equals(id),v);
    }

    /** 账户、币种和隔离域均须一致。 */
    public PilotFinance.Balance balance(long owner,PilotFinance.Operator op) {
        var v=call(()->decode(stub().getBalance(AccountKey.newBuilder().setScope(scope).setAdvertiserId(owner)
                .setOperator(encode(op)).build())));
        return bound(v.accountId()==owner && "ISOLATED".equals(v.traffic()) && "CNY".equals(v.currency()),v);
    }

    private FinancialQuery financial(long owner,PilotFinance.Operator op,String cursor,int limit) {
        var q=FinancialQuery.newBuilder().setScope(scope).setAdvertiserId(owner).setOperator(encode(op)).setLimit(limit);
        if(cursor!=null) q.setCursor(cursor);
        return q.build();
    }

    /** 查询资金审批记录。 */
    public Page<PilotFinance.Receipt> commands(long owner,PilotFinance.Operator op,String cursor,int limit) {
        return call(()->decode(stub().commands(financial(owner,op,cursor,limit))));
    }

    /** 查询凭证。 */
    public Page<PilotFinance.Entry> entries(long owner,PilotFinance.Operator op,String cursor,int limit) {
        return call(()->decode(stub().entries(financial(owner,op,cursor,limit))));
    }

    /** 查询账期。 */
    public Page<PilotFinance.Statement> statements(long owner,PilotFinance.Operator op,String cursor,int limit) {
        return call(()->decode(stub().statements(financial(owner,op,cursor,limit))));
    }

    /** 按管理引用回查脱敏事件。 */
    public PilotConversions.View detail(long owner,UUID audit) {
        var v=call(()->decode(stub().conversionStatus(AuditKey.newBuilder().setScope(scope).setAdvertiserId(owner)
                .setAuditId(audit.toString()).build())));
        return bound(v.id().equals(audit),v);
    }

    /** 在批准时间窗内按广告主查询。 */
    public Page<PilotConversions.View> results(long owner,String cursor,long start,long end,int limit) {
        var q=AuditQuery.newBuilder().setScope(scope).setAdvertiserId(owner).setStartMs(start).setEndMs(end).setLimit(limit);
        if(cursor!=null) q.setCursor(cursor);
        return call(()->decode(stub().conversions(q.build())));
    }
}
