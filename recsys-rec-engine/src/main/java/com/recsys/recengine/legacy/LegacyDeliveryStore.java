package com.recsys.recengine.legacy;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.common.behavior.LegacyDelivery.*;
import com.recsys.common.dto.RecommendItem;
import com.recsys.platform.security.*;
import com.recsys.platform.web.DeliveryEnvelope;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.persistence.mapper.primary.LegacyDeliveryMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.stream.IntStream;
import static com.recsys.platform.web.PersonalRequests.*;

/** 引擎对旧交付的唯一权威。新批次及其发送义务必须先提交，不能回落到异步曝光。 */
@Component
@ConditionalOnProperty(name="recsys.legacy-delivery.enabled",havingValue="true")
public final class LegacyDeliveryStore {
    final LegacyDeliveryMapper sql;
    final String scope;
    final String source;
    private final TransactionTemplate tx;
    private final boolean capture;

    public LegacyDeliveryStore(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,AuthProperties auth,
                               @Value("${recsys.integration.scope}") String scope,
                               @Value("${recsys.legacy-delivery.capture:false}") boolean capture,
                               @Value("${recsys.personal.enabled:false}") boolean personal) {
        PersonalAccess.requireSecure(auth);
        if(personal || !LegacyDelivery.validScope(scope)) throw new IllegalArgumentException("来源必须与本人试点分离");
        this.scope=scope;this.capture=capture;
        sql=sessions.getMapper(LegacyDeliveryMapper.class);
        var ds=sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource();
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setTimeout(4);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        source=Objects.requireNonNull(sql.binding(scope,capture),"兼容交付来源未登记或未激活");
    }

    /** 核对和排空期间保留原命名空间，拒绝新签发。 */
    public String scope() { return scope; }

    /** 只保存分配到本次实际返回物品的排序证据，不携带特征、搜索词和用户画像。 */
    public LegacyDelivery commit(long user,String scene,String bucket,List<RecommendItem> items,
                                 String version,RankRouter.Decision decision) {
        if(!capture) throw unavailable();
        var ranked=new HashSet<Long>();
        if(decision!=null) decision.items().forEach(i->ranked.add(i.itemId()));
        var rows=IntStream.range(0,items.size()).mapToObj(i->{
            var item=items.get(i);
            return new Slot(item.exposureId(),item.itemId(),i+1,ranked.contains(item.itemId()));
        }).toList();
        Ranking path=decision==null?null:new Ranking(decision.requested(),decision.served(),decision.reason(),decision.artifact());
        return tx.execute(ignored->{
            if(!source.equals(sql.binding(scope,true))) throw unavailable();
            var batch=new LegacyDelivery(1,scope,source,UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                    user,scene,bucket,sql.now(),version,path,rows);
            var envelope=DeliveryEnvelope.freeze(batch);
            if(sql.batch(batch,envelope)!=1 || sql.exposures(batch)!=rows.size() || sql.enqueue(batch)!=1) throw unavailable();
            return batch;
        });
    }

    /** 投影未到时按已登记的来源和曝光核对，缺失不得编造空分桶。 */
    public Proof lookup(Query query) {
        if(!scope.equals(query.scope()) || !source.equals(query.sourceId())) throw denied();
        var row=sql.proof(query);
        if(row==null) throw missing();
        return new Proof(query,row.bucket(),row.scene(),row.issuedMs());
    }
}
