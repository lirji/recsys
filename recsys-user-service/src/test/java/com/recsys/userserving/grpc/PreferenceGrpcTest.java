package com.recsys.userserving.grpc;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.Preferences.*;
import com.recsys.platform.security.AuthProperties;
import com.recsys.proto.PreferenceWire;
import com.recsys.proto.security.InternalAuthGrpcClientInterceptor;
import com.recsys.proto.security.InternalAuthGrpcServerInterceptor;
import com.recsys.proto.user.v1.*;
import com.recsys.user.PreferenceService;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实回环 RPC。即使通用拦截器允许匿名，其他服务也不能代替推荐引擎访问偏好。 */
class PreferenceGrpcTest {
    final String secret=UUID.randomUUID().toString();
    final String header="x-internal-auth";
    final PreferenceService users=mock(PreferenceService.class);
    final PersonalIdentity person=PersonalIdentity.fromClaims("test","issuer","org","u","app",null);
    final PersonalScope scope=PreferenceWire.owner(person);
    private Server server;
    private ManagedChannel channel;

    @BeforeEach void setup() throws Exception {
        var auth=new AuthProperties();
        auth.setInternalSecret(secret);
        server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                .addService(new PreferenceGrpcService(users,auth))
                .intercept(new InternalAuthGrpcServerInterceptor(header,secret,false)).build().start();
        channel=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
    }

    @AfterEach void stop() throws Exception {
        if(channel!=null) channel.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
        if(server!=null) server.shutdownNow().awaitTermination(5,TimeUnit.SECONDS);
    }

    private PersonalPreferencesGrpc.PersonalPreferencesBlockingStub call(String name,String role) {
        var stub=PersonalPreferencesGrpc.newBlockingStub(channel).withDeadlineAfter(5,TimeUnit.SECONDS);
        return name==null?stub:stub.withInterceptors(new InternalAuthGrpcClientInterceptor(header,name,role,30,secret));
    }

    @Test void callerAndRoleAreBothRequired() {
        for(var client:List.of(call(null,null),call("recsys-behavior","SERVICE"),call("recsys-rec-engine","ADMIN"))){
            assertThatThrownBy(()->client.read(scope)).isInstanceOfSatisfying(StatusRuntimeException.class,
                    e->assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
        }
        verifyNoInteractions(users);
    }

    @Test void incompleteProofIsNeverInterpretedAsEmptyAndUnknownResultIsNotReplayed() {
        var client=call("recsys-rec-engine","SERVICE");
        var ruleId=UUID.randomUUID();
        var c=new Change(UUID.randomUUID(),0,Kind.BLOCK_ITEM,UUID.randomUUID(),42L,null,null);
        var r=new Receipt(c.commandId(),c.intent(),c.kind(),ruleId,1);
        var prefs=new Snapshot(2,1,true,false,true,List.of(new Rule(ruleId,Kind.BLOCK_ITEM,"42",0,null,1)));
        when(users.read(person)).thenReturn(prefs);
        when(users.change(person,c)).thenReturn(r).thenThrow(new PublicErrorException(ErrorCode.CONFLICT));
        when(users.find(person,c.commandId())).thenReturn(Optional.of(r));
        var wire=client.read(scope);
        assertThat(PreferenceWire.snapshot(person,wire)).isEqualTo(prefs);
        assertThatThrownBy(()->PreferenceWire.snapshot(person,wire.toBuilder().clearRules().build())).isInstanceOf(IllegalArgumentException.class);
        var request=PreferenceWire.request(person,c);
        assertThat(PreferenceWire.receipt(person,c.commandId(),client.change(request))).isEqualTo(r);
        assertThatThrownBy(()->client.change(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
                e->assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.ABORTED));
        var lookup=client.lookup(PreferenceLookup.newBuilder().setOwner(scope).setCommandId(c.commandId().toString()).build());
        assertThat(PreferenceWire.lookup(person,c.commandId(),lookup)).contains(r);
        verify(users,times(2)).change(person,c);
    }
}
