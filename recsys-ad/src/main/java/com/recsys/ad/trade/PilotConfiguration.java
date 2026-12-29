package com.recsys.ad.trade;

import com.recsys.ad.billing.SandboxOwnerCondition;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import javax.sql.DataSource;

/** 仅在当前计费所有者装配隔离交易。远程引擎不直接连接或写入投放库。 */
@Configuration(proxyBeanMethods=false)
@Conditional(SandboxOwnerCondition.class)
@ConditionalOnProperty(name="recsys.ad.pilot.enabled",havingValue="true")
public class PilotConfiguration {
    /** 激活前必须显式绑定隔离范围和投放库。 */
    @Bean public PilotStore pilotStore(@Qualifier("adDbSqlSessionTemplate") SqlSessionTemplate sessions,
            @Qualifier("adDbDataSource") DataSource db,@Value("${recsys.integration.scope:}") String scope) {
        return new PilotStore(sessions,db,scope);
    }

    /** 仅演练渠道具有装配入口，关创建后仍能回查已受理交易。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.finance",havingValue="true")
    public IsolatedChannel isolatedChannel(PilotStore store) {return new IsolatedChannel(store);}

    /** 隔离账本与签发共用投放库，不接受浏览器提供的渠道配置。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.finance",havingValue="true")
    public FinanceCommandService pilotFinance(PilotStore store,IsolatedChannel channel) {
        return new FinanceCommandService(store,channel);
    }

    /** 目录发布和交易都绑定本机指定的唯一权威广告源，缺配置不能启动试点。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.campaigns",havingValue="true")
    public CampaignProjection campaignProjection(PilotStore store,
            @Value("${recsys.ad.pilot.catalog-source}") java.util.UUID source) {
        return new CampaignProjection(store,source);
    }

    /** 只有授权的资金和目录依赖全部存在才可签发，关闭新资格请使用版位开关。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.delivery",havingValue="true")
    public PilotSettlement pilotSettlement(PilotStore store,CampaignProjection books,FinanceCommandService finance) {
        return new PilotSettlement(store,books);
    }

    /** 仅复用纯候选和混排，不注入旧扣款与曝光记录器。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.delivery",havingValue="true")
    public PilotDeliveryService pilotDelivery(PilotSettlement payments,com.recsys.ad.AdPipeline pipeline,
            com.recsys.ad.AdMixer mixer,org.springframework.beans.factory.ObjectProvider<TrialAssignmentService> trials) {
        return new PilotDeliveryService(payments,mixer,pipeline::pilotCandidates,trials.getIfAvailable());
    }

    /** 独立来源核验与原资格在同一计费所有者处理。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.conversions",havingValue="true")
    public ConversionAttributionService pilotConversions(PilotSettlement payments,
            org.springframework.beans.factory.ObjectProvider<TrialAssignmentService> trials) {
        return new ConversionAttributionService(payments,trials.getIfAvailable());
    }

    /** 事实发送单独开关。仅有恢复执行器时，事实积压在原投放库。 */
    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name={"recsys.ad.pilot.worker","recsys.ad.pilot.relay"},havingValue="true")
    public PilotKafkaSink pilotSink(PilotStore store,org.springframework.core.env.Environment env) {
        return PilotKafkaSink.from(store.scope,env);
    }

    /** 所有依赖显式启用后才能续办，不注册全局定时器。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.worker",havingValue="true")
    public PilotWorker pilotWorker(PilotSettlement settlement,FinanceCommandService finance,
            ConversionAttributionService conversions,io.micrometer.core.instrument.MeterRegistry metrics,
            org.springframework.beans.factory.ObjectProvider<PilotKafkaSink> sink) {
        return new PilotWorker(settlement,finance,conversions,metrics,sink.getIfAvailable());
    }

    /** 受理独立分配的开关不启用旧版采样、模拟或增量出价。 */
    @Bean @ConditionalOnProperty(name="recsys.ad.pilot.trials",havingValue="true")
    public TrialAssignmentService trialAssignments(PilotStore store) { return new TrialAssignmentService(store); }
}
