package com.recsys.recengine.user;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PreferenceAuthority;
import com.recsys.common.personal.Preferences.*;
import com.recsys.proto.PreferenceWire;
import com.recsys.proto.user.v1.PersonalPreferencesGrpc;
import com.recsys.proto.user.v1.PreferenceLookup;
import io.grpc.StatusRuntimeException;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** 远端权威不可用时严禁回落到本地影子库或空规则。写请求丢回执时由页面主动按原号核对。 */
@Component
@Primary
@ConditionalOnProperty(name="recsys.user.serving.mode",havingValue="grpc")
public final class GrpcPreferenceGateway implements PreferenceAuthority {
    @GrpcClient("user")
    private PersonalPreferencesGrpc.PersonalPreferencesBlockingStub client;

    /** 只交付完整且匹配请求范围的规则。 */
    @Override public Snapshot read(PersonalIdentity p) {
        return call(()->PreferenceWire.snapshot(p,client.read(PreferenceWire.owner(p))));
    }

    /** 核验命令号、意图和版本递进，不接受其他操作的完成结果。 */
    @Override public Receipt change(PersonalIdentity p,Change c) {
        return call(()->{
            var receipt=PreferenceWire.receipt(p,c.commandId(),client.change(PreferenceWire.request(p,c)));
            if(!c.intent().equals(receipt.intent()) || c.kind()!=receipt.kind() || c.expectedVersion()+1!=receipt.version()
                    || c.ruleId()!=null && !c.ruleId().equals(receipt.ruleId())) {
                throw new IllegalArgumentException("回执与意图不符");
            }
            return receipt;
        });
    }

    /** 明确查无记录时才返回空。 */
    @Override public Optional<Receipt> find(PersonalIdentity p,UUID id) {
        return call(()->PreferenceWire.lookup(p,id,client.lookup(PreferenceLookup.newBuilder()
                .setOwner(PreferenceWire.owner(p)).setCommandId(id.toString()).build())));
    }

    private static <T> T call(Supplier<T> rpc) {
        try { return rpc.get(); }
        catch(StatusRuntimeException failure) {
            throw new PublicErrorException(switch(failure.getStatus().getCode()) {
                case PERMISSION_DENIED,UNAUTHENTICATED -> ErrorCode.FORBIDDEN;
                case ABORTED -> ErrorCode.CONFLICT;
                case INVALID_ARGUMENT -> ErrorCode.VALIDATION_FAILED;
                default -> ErrorCode.SERVICE_UNAVAILABLE;
            });
        } catch(RuntimeException failure) { throw new PublicErrorException(ErrorCode.SERVICE_UNAVAILABLE); }
    }
}
