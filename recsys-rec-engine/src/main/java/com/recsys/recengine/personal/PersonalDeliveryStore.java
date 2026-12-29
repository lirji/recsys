package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.recengine.persistence.mapper.primary.PersonalDeliveryMapper;
import com.recsys.recengine.persistence.mapper.primary.PersonalDeliveryMapper.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 所有本地写入使用与 Mapper 相同的数据源。外部候选、画像和内容查询均在持锁前完成。 */
@Component
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
final class PersonalDeliveryStore {
    final PersonalDeliveryMapper sql;
    private final TransactionTemplate tx;

    PersonalDeliveryStore(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions) {
        this.sql=sessions.getMapper(PersonalDeliveryMapper.class);
        var db=sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource();
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(db));
        this.tx.setTimeout(5);
    }

    /** 同一意图并发登记只采用数据库赢家，不能覆盖已冻结的版本。 */
    Operation start(Start request) {
        return tx.execute(t->{
            sql.start(request);
            Operation operation=sql.operation(request.owner(),request.operation());
            if(operation==null || !operation.intent().equals(request.intent())) throw conflict();
            return operation;
        });
    }

    /** 空选择不生成 IN ()，大批召回限制每次发送给主库的参数数。 */
    Set<Long> permitted(PersonalIdentity person,List<Long> ids) {
        var allowed=new HashSet<Long>();
        for(int start=0;start<ids.size();start+=512) {
            allowed.addAll(sql.allowed(person,ids.subList(start,Math.min(ids.size(),start+512))));
        }
        return allowed;
    }

    /** 先以 fence 校验归属，再写最终槽位，插入任意一项失败则整个交付保持未完成。 */
    boolean complete(PersonalIdentity person,Result result,List<Entry> items,SessionUsage usage) {
        return complete(person,result,items,usage,null);
    }

    /** 目标证据和最终槽位在同一事务提交，回退不伪造五头输出。 */
    boolean complete(PersonalIdentity person,Result result,List<Entry> items,SessionUsage usage,ObjectivePilot.Decision objective) {
        return complete(person,result,items,usage,objective,null);
    }

    /** 检索证据与交付、槽位同成同败，仅保留真实签发物品的来源。 */
    boolean complete(PersonalIdentity person,Result result,List<Entry> items,SessionUsage usage,
                     ObjectivePilot.Decision objective,SearchPipeline.Decision search) {
        return Boolean.TRUE.equals(tx.execute(t->{
            if(result.slots()!=items.size()) throw unavailable();
            if(sql.freeze(result)!=1) return false;
            for(Entry item:items) {
                if(sql.slot(person.scope(),result.deliveryId(),item)!=1) throw unavailable();
            }
            if(usage!=null && sql.usage(usage)!=1) throw unavailable();
            if(search!=null) {
                var head=search.head();
                if(objective!=null || sql.search(new SearchAttempt(result.deliveryId(),search.lexical(),search.semantic(),
                        search.image(),search.rerank(),head==null?null:head.revision(),head==null?null:head.digest(),
                        search.vectorVersion(),search.imageVersion(),search.modelVersion()))!=1) throw conflict();
                for(var slot:items) {
                    var rank=search.ranks().get(slot.itemId());
                    if(rank==null || sql.searchRank(person.scope(),result.deliveryId(),rank)!=1) throw unavailable();
                }
            }
            if(objective!=null) {
                if(sql.recordObjective(result.deliveryId(),objective.manifest(),objective.outcome())!=1) throw conflict();
                if(objective.applied()) for(var item:items) {
                    var score=objective.scores().get(item.itemId());
                    if(score==null || sql.contribution(person.scope(),result.deliveryId(),item.itemId(),score)!=1) throw unavailable();
                }
            }
            audit(person,"ISSUE",result.deliveryId());
            return true;
        }));
    }

    /** 禁止把资格引用、用户明文和内部得分写入访问日志。 */
    void audit(PersonalIdentity person,String op,String ref) {
        if(sql.audit(person,op,ref)!=1) throw unavailable();
    }
}
