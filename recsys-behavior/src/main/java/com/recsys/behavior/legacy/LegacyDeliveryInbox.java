package com.recsys.behavior.legacy;

import com.recsys.behavior.persistence.mapper.primary.LegacyInboxMapper;
import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.common.behavior.LegacyDelivery.*;
import com.recsys.platform.security.*;
import com.recsys.platform.web.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.Objects;
import java.util.function.Function;
import static com.recsys.platform.web.PersonalRequests.*;

/** 兼容交付一次投影。与本人流量分库，严禁用旧展示事实充当可见回执。 */
@Component
@ConditionalOnProperty(name="recsys.legacy-delivery.enabled",havingValue="true")
public final class LegacyDeliveryInbox {
    private final LegacyInboxMapper sql;
    private final TransactionTemplate tx;
    private final String scope;
    private final String source;
    private final Function<Query,Proof> lookup;

    @Autowired
    public LegacyDeliveryInbox(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,AuthProperties auth,
                               @Value("${recsys.integration.scope}") String scope,
                               @Value("${recsys.legacy-delivery.engine-url}") URI endpoint,
                               @Value("${recsys.behavior.events.capture-enabled:false}") boolean reliable,
                               @Value("${recsys.personal.enabled:false}") boolean personal) {
        this(sessions,scope,remote(auth,endpoint),reliable,personal);
    }

    LegacyDeliveryInbox(SqlSessionTemplate sessions,String scope,Function<Query,Proof> lookup,
                        boolean reliable,boolean personal) {
        if(!LegacyDelivery.validScope(scope) || !reliable || personal) {
            throw new IllegalArgumentException("兼容交付需要独占来源和可靠点击捕获");
        }
        sql=sessions.getMapper(LegacyInboxMapper.class);
        var ds=sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource();
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(5);
        this.scope=scope;
        this.lookup=lookup;
        // 停收后仍能重启核对原签发。只在下面的写事务中要求来源处于激活态。
        source=Objects.requireNonNull(sql.binding(scope,false),"兼容来源未登记");
    }

    private static Function<Query,Proof> remote(AuthProperties auth,URI endpoint) {
        var client=new InternalServiceHttp(auth,endpoint,InternalServiceHttp.Channel.LEGACY_LOOKUP);
        return q->client.post(LegacyDelivery.LOOKUP,q,Proof.class);
    }

    /** 同一消息重复交付必须逐字一致，先前投影失败则连同占位一起回滚。 */
    public Ack accept(DeliveryEnvelope message) {
        var b=message.verify(scope);
        if(!source.equals(b.sourceId())) throw denied();
        var receipt=new Ack(scope,b.deliveryId(),b.eventId(),message.digest());
        return tx.execute(ignored->{
            if(!source.equals(sql.binding(scope,true))) throw denied();
            if(sql.batch(b,message)==0) {
                if(!message.digest().equals(sql.digest(b))) throw conflict();
                return receipt;
            }
            if(sql.exposures(b)!=b.slots().size() || sql.project(b)!=b.slots().size()) throw unavailable();
            var scored=b.slots().stream().filter(Slot::scored).map(Slot::exposureId).toList();
            if(!scored.isEmpty() && sql.evidence(b,scored)!=scored.size()) throw unavailable();
            return receipt;
        });
    }

    /** 原始点击先查本库。尚未投影时只读核对同一受权引擎，未知不得降级为无曝光的新点击。 */
    public Proof proof(String exposure,long user,long item) {
        if(!LegacyDelivery.matches(scope,exposure)) throw denied();
        var q=new Query(scope,source,exposure,user,item);
        var row=sql.proof(q);
        if(row!=null) return new Proof(q,row.bucket(),row.scene(),row.issuedMs());
        var proof=lookup.apply(q);
        if(proof==null || !q.equals(proof.query())) throw unavailable();
        return proof;
    }
}
