package com.recsys.advertiser.pilot;

import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.advertiser.catalog.*;
import com.recsys.advertiser.persistence.mapper.primary.*;
import com.recsys.platform.security.AuthProperties;
import com.recsys.proto.pilot.PilotClient;
import com.recsys.proto.pilot.v1.PilotTradeGrpc;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Duration;

/** 管理服务只写可靠目录，不直接访问投放账本。令牌采用已有的 gRPC 服务拦截器。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="recsys.ad.pilot.admin",havingValue="true")
public class PilotAdminConfiguration {
    @GrpcClient("ad-serving") private PilotTradeGrpc.PilotTradeBlockingStub stub;

    /** 禁止演练使用默认调用者或共享开发密钥。 */
    @Bean public PilotAccess pilotAccess(AuthProperties auth,AdvertiserAuthz authz,
            @Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.ad.pilot.advertiser-caller:recsys-advertiser}") String caller) {
        if("recsys".equals(caller) || !caller.equals(auth.getServiceName())) throw new IllegalStateException("请配置广告主服务独立身份");
        return new PilotAccess(auth,authz,scope);
    }

    /** 独立调用者只有通过配置约束后才可连接投放服务。 */
    @Bean public PilotClient pilotTransport(@Value("${recsys.integration.scope}") String scope,PilotAccess access) {
        return new PilotClient(scope,()->stub);
    }

    /** 计划依赖可靠目录和双分片第三版迁移。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.campaigns",havingValue="true")
    public CampaignService campaignService(@Value("${recsys.integration.scope}") String scope,CatalogProperties policy,
            CatalogLocalTransactions tx,CatalogLocalMapper local,CatalogBusinessMapper business,CampaignMapper mapper,
            CatalogTaskMapper tasks,CatalogJson json,PilotClient client) {
        return new CampaignService(scope,policy,tx,local,business,mapper,tasks,json,client);
    }

    /** 专用模拟库的控制角色不能读取轨迹，也不复用投放、目录与派生库凭据。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.simulations",havingValue="true")
    public SimulationService simulations(CampaignService campaigns,
            @Value("${recsys.integration.scope}") String scope,
            @Value("${recsys.simulation.jdbc-url}") String jdbc,
            @Value("${recsys.simulation.db-user}") String user,
            @Value("${recsys.simulation.db-password}") String password) throws Exception {
        if(!jdbc.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank())
            throw new IllegalArgumentException("模拟控制账号未配置");
        return new SimulationService(scope,campaigns,new org.springframework.jdbc.datasource.DriverManagerDataSource(jdbc,user,password));
    }

    /** 按原号续投，不在持有目录事务时调用远程服务。 */
    @Bean(destroyMethod="close") @ConditionalOnProperty(name="recsys.ad.pilot.campaign-worker",havingValue="true")
    public AutoCloseable campaignPublisher(CampaignService service) {
        var timer=new ThreadPoolTaskScheduler();
        timer.setThreadNamePrefix("campaign-publish-");
        timer.setPoolSize(1);
        timer.initialize();
        var execution=timer.scheduleWithFixedDelay(()->service.drain(8),Duration.ofSeconds(3));
        return ()->{execution.cancel(false);timer.shutdown();};
    }
}
