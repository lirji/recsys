package com.recsys.userserving.grpc;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.proto.PreferenceWire;
import com.recsys.proto.grpc.GrpcErrors;
import com.recsys.proto.security.InternalAuthGrpcServerInterceptor;
import com.recsys.proto.user.v1.*;
import com.recsys.user.PreferenceService;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import net.devh.boot.grpc.server.service.GrpcService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.function.Supplier;

/** 仅推荐引擎可通过已经认证的服务身份调用。普通登录和宽松模式下的匿名调用均拒绝。 */
@GrpcService
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class PreferenceGrpcService extends PersonalPreferencesGrpc.PersonalPreferencesImplBase {
    private final PreferenceService users;

    public PreferenceGrpcService(PreferenceService users,AuthProperties auth) {
        PersonalAccess.requireSecure(auth);
        this.users=users;
    }

    /** 完整规则读。 */
    @Override public void read(PersonalScope request,StreamObserver<PreferenceSnapshot> observer) {
        reply(observer,()->PreferenceWire.snapshot(request,users.read(PreferenceWire.person(request))));
    }

    /** 提交原号命令，未知结果不生成回执。 */
    @Override public void change(PreferenceRequest request,StreamObserver<PreferenceResult> observer) {
        reply(observer,()->PreferenceWire.result(request.getOwner(),users.change(
                PreferenceWire.person(request.getOwner()),PreferenceWire.change(request))));
    }

    /** 已授权但查无原号与依赖失联分开表达。 */
    @Override public void lookup(PreferenceLookup request,StreamObserver<PreferenceLookupResult> observer) {
        reply(observer,()->{
            var r=users.find(PreferenceWire.person(request.getOwner()),PreferenceWire.uuid(request.getCommandId()));
            var result=PreferenceLookupResult.newBuilder();
            r.ifPresentOrElse(v->result.setReceipt(PreferenceWire.result(request.getOwner(),v)),()->result.setMissing(true));
            return result.build();
        });
    }

    private static <T> void reply(StreamObserver<T> observer,Supplier<T> fn) {
        if(!"recsys-rec-engine".equals(InternalAuthGrpcServerInterceptor.SERVICE_SUBJECT.get())) {
            observer.onError(GrpcErrors.exception(Status.Code.PERMISSION_DENIED,ErrorCode.RPC_INTERNAL_CALLER_FORBIDDEN));
            return;
        }
        T result;
        try { result=fn.get(); }
        catch(PublicErrorException e) {
            var status=switch(e.errorCode()) {
                case FORBIDDEN -> Status.Code.PERMISSION_DENIED;
                case CONFLICT -> Status.Code.ABORTED;
                default -> Status.Code.UNAVAILABLE;
            };
            observer.onError(GrpcErrors.exception(status,e.errorCode()));
            return;
        } catch(IllegalArgumentException invalid) {
            observer.onError(GrpcErrors.exception(Status.Code.INVALID_ARGUMENT,ErrorCode.VALIDATION_FAILED));
            return;
        } catch(RuntimeException unavailable) {
            observer.onError(GrpcErrors.exception(Status.Code.UNAVAILABLE,ErrorCode.SERVICE_UNAVAILABLE));
            return;
        }
        observer.onNext(result);
        observer.onCompleted();
    }
}
