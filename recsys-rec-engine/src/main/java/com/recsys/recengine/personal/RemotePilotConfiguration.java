package com.recsys.recengine.personal;

import com.recsys.common.ad.pilot.PilotDelivery;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.proto.pilot.PilotClient;
import com.recsys.proto.pilot.v1.PilotTradeGrpc;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

/** 远程模式仅持有服务客户端，不装配本地隔离账本和定时执行器。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.ad.pilot.edge"},havingValue="true")
@Conditional(RemotePilotConfiguration.GrpcMode.class)
public class RemotePilotConfiguration {
    @GrpcClient("ad-serving") private PilotTradeGrpc.PilotTradeBlockingStub stub;

    /** 在同一个配置类上核对全部开关，避免组件扫描单独注册远程客户端。 */
    static final class GrpcMode implements Condition {
        @Override public boolean matches(ConditionContext context,org.springframework.core.type.AnnotatedTypeMetadata metadata) {
            return "grpc".equals(context.getEnvironment().getProperty("recsys.ad.serving.mode"));
        }
    }

    /** 服务签名和调用方名称分别验证，禁止通用服务身份代表推荐引擎。 */
    @Bean PilotDelivery.Owner pilotOwner(@Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.ad.pilot.engine-caller:recsys-rec-engine}") String caller,AuthProperties auth) {
        PersonalAccess.requireSecure(auth);
        if("recsys".equals(caller) || !caller.equals(auth.getServiceName()))
            throw new IllegalStateException("引擎试点必须绑定独立服务身份");
        return new PilotClient(scope,()->stub);
    }
}
