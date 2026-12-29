package com.recsys.adserving.grpc;

import com.recsys.ad.trade.*;
import com.recsys.common.error.*;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.proto.grpc.GrpcErrors;
import com.recsys.proto.pilot.v1.*;
import com.recsys.proto.security.InternalAuthGrpcServerInterceptor;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import net.devh.boot.grpc.server.service.GrpcService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.function.Supplier;

import static com.recsys.proto.pilot.PilotWire.*;

/** 仅显式服务身份可达，资金、目录、回传和引擎按职责分离，禁止普通网关令牌冒充。 */
@GrpcService
@ConditionalOnProperty(name="recsys.ad.pilot.rpc",havingValue="true")
public final class PilotTradeGrpcService extends PilotTradeGrpc.PilotTradeImplBase {
    private final String scope;
    private final String engine;
    private final String advertiser;
    private final PilotDeliveryService delivery;
    private final CampaignProjection books;
    private final FinanceCommandService funds;
    private final ConversionAttributionService results;

    /** 启用聚合试点接口时所有依赖和独立服务身份必须显式就绪。 */
    public PilotTradeGrpcService(AuthProperties auth,@Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.ad.pilot.engine-caller:recsys-rec-engine}") String engine,
            @Value("${recsys.ad.pilot.advertiser-caller:recsys-advertiser}") String advertiser,
            PilotDeliveryService delivery,CampaignProjection books,FinanceCommandService funds,ConversionAttributionService results) {
        PersonalAccess.requireSecure(auth);
        if(!scope.matches("[A-Za-z0-9_-]{1,48}") || !trusted(engine) || !trusted(advertiser) || engine.equals(advertiser))
            throw new IllegalStateException("试点调用身份与范围必须明确且分离");
        this.scope=scope;
        this.engine=engine;
        this.advertiser=advertiser;
        this.delivery=delivery;
        this.books=books;
        this.funds=funds;
        this.results=results;
    }

    private static boolean trusted(String id) {
        return id!=null && !id.equals("recsys") && id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");
    }

    private <T> void handle(String from,String range,StreamObserver<T> sink,Supplier<T> action) {
        String caller=InternalAuthGrpcServerInterceptor.SERVICE_SUBJECT.get();
        if(caller==null) {
            sink.onError(GrpcErrors.exception(Status.Code.UNAUTHENTICATED,ErrorCode.UNAUTHENTICATED));
            return;
        }
        if(!from.equals(caller) || !scope.equals(range)) {
            sink.onError(GrpcErrors.exception(Status.Code.PERMISSION_DENIED,ErrorCode.FORBIDDEN));
            return;
        }
        T result;
        try {result=action.get();}
        catch(PublicErrorException failure) {
            Status.Code code=switch(failure.errorCode()) {
                case BAD_REQUEST -> Status.Code.INVALID_ARGUMENT;
                case CONFLICT -> Status.Code.ALREADY_EXISTS;
                case FORBIDDEN -> Status.Code.PERMISSION_DENIED;
                case NOT_FOUND -> Status.Code.NOT_FOUND;
                default -> Status.Code.UNAVAILABLE;
            };
            sink.onError(GrpcErrors.exception(code,failure.errorCode()));
            return;
        } catch(IllegalArgumentException invalid) {
            sink.onError(GrpcErrors.exception(Status.Code.INVALID_ARGUMENT,ErrorCode.BAD_REQUEST));
            return;
        } catch(RuntimeException unknown) {
            sink.onError(GrpcErrors.exception(Status.Code.UNAVAILABLE,ErrorCode.SERVICE_UNAVAILABLE));
            return;
        }
        sink.onNext(result);
        sink.onCompleted();
    }

    /** 原上下文签发。 */
    @Override public void issue(DeliveryCall q,StreamObserver<Delivery> sink) {
        handle(engine,q.getScope(),sink,
                ()->encode(delivery.issue(decode(q.getActor()),uuid(q.getCommandId()),decode(q.getRequest()),decode(q.getContext()))));
    }

    /** 原号操作回查。 */
    @Override public void operation(DeliveryKey q,StreamObserver<Delivery> sink) {
        handle(engine,q.getScope(),sink,
                ()->encode(delivery.operation(decode(q.getActor()),uuid(q.getCommandId()))));
    }

    /** 绑定资格回执。 */
    @Override public void receive(ProofCall q,StreamObserver<ProofResult> sink) {
        handle(engine,q.getScope(),sink,
                ()->encode(delivery.receive(decode(q.getActor()),uuid(q.getCommandId()),decode(q.getRequest()))));
    }

    /** 按原号查收件。 */
    @Override public void receipt(DeliveryKey q,StreamObserver<ProofResult> sink) {
        handle(engine,q.getScope(),sink,
                ()->encode(delivery.receipt(decode(q.getActor()),uuid(q.getCommandId()))));
    }

    /** 全量计划确认。 */
    @Override public void publish(Book q,StreamObserver<Applied> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(books.publish(decode(q))));
    }

    /** 受信来源业务结果。 */
    @Override public void submitResult(ResultCall q,StreamObserver<ResultReceipt> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(results.receive(decode(q.getPeer()),uuid(q.getEventId()),decode(q.getRequest()))));
    }

    /** 来源原号状态。 */
    @Override public void queryResult(ResultKey q,StreamObserver<ResultReceipt> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(results.query(decode(q.getPeer()),uuid(q.getEventId()))));
    }

    /** 独立成熟结果。 */
    @Override public void recordOutcome(OutcomeCall q,StreamObserver<Recorded> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->{results.observe(decode(q.getPeer()),uuid(q.getEventId()),decode(q.getRequest()));return Recorded.getDefaultInstance();});
    }

    /** 资金申请或复核。 */
    @Override public void submitFunds(FundCall q,StreamObserver<FundReceipt> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(funds.submit(q.getAdvertiserId(),decode(q.getOperator()),uuid(q.getCommandId()),decode(q.getRequest()))));
    }

    /** 资金原号查询。 */
    @Override public void getFunds(FundKey q,StreamObserver<FundReceipt> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(funds.get(q.getAdvertiserId(),decode(q.getOperator()),uuid(q.getCommandId()))));
    }

    /** 只读隔离余额。 */
    @Override public void getBalance(AccountKey q,StreamObserver<Balance> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(funds.balance(q.getAdvertiserId(),decode(q.getOperator()))));
    }

    /** 资金命令分页。 */
    @Override public void commands(FinancialQuery q,StreamObserver<FundReceiptPage> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encodeFundReceiptPage(funds.commands(q.getAdvertiserId(),decode(q.getOperator()),q.hasCursor()?q.getCursor():null,q.getLimit())));
    }

    /** 不可变凭证分页。 */
    @Override public void entries(FinancialQuery q,StreamObserver<EntryPage> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encodeEntryPage(funds.entries(q.getAdvertiserId(),decode(q.getOperator()),q.hasCursor()?q.getCursor():null,q.getLimit())));
    }

    /** 日结状态分页。 */
    @Override public void statements(FinancialQuery q,StreamObserver<StatementPage> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encodeStatementPage(funds.statements(q.getAdvertiserId(),decode(q.getOperator()),q.hasCursor()?q.getCursor():null,q.getLimit())));
    }

    /** 脱敏业务结果。 */
    @Override public void conversionStatus(AuditKey q,StreamObserver<AuditView> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encode(results.detail(q.getAdvertiserId(),uuid(q.getAuditId()))));
    }

    /** 授权窗口内结果列表。 */
    @Override public void conversions(AuditQuery q,StreamObserver<AuditViewPage> sink) {
        handle(advertiser,q.getScope(),sink,
                ()->encodeAuditViewPage(results.list(q.getAdvertiserId(),q.hasCursor()?q.getCursor():null,q.getStartMs(),q.getEndMs(),q.getLimit())));
    }
}
