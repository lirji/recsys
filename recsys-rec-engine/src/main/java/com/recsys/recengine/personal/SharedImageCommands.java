package com.recsys.recengine.personal;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recengine.persistence.mapper.primary.ImageCommandMapper;
import com.recsys.recengine.persistence.mapper.primary.ImageCommandMapper.Row;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.function.LongFunction;
import static com.recsys.platform.web.PersonalRequests.*;

/** 仅登记批准的合成图案引用。短事务串行维护全局限额，授权和特征计算在锁外。 */
@Component
@ConditionalOnProperty(prefix="recsys.personal.images",name={"enabled","shared"},havingValue="true")
final class SharedImageCommands {
    private final ImageCommandMapper sql;
    private final TransactionTemplate tx;
    private final String scope;

    SharedImageCommands(@Qualifier("sqlSessionTemplate") SqlSessionTemplate sessions,
                        @Value("${recsys.integration.scope}") String scope) {
        this.scope=scope;
        sql=sessions.getMapper(ImageCommandMapper.class);
        tx=new TransactionTemplate(new DataSourceTransactionManager(
                sessions.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource()));
        tx.setTimeout(5);
    }

    private <T> T locked(PersonalIdentity p,LongFunction<T> action) {
        if (p!=null && !scope.equals(p.scope())) throw denied();
        return tx.execute(status -> {
            sql.lockScope(scope);
            long now=sql.now();
            sql.expire(scope,now);
            sql.purge(scope,now-600000);
            return action.apply(now);
        });
    }

    private static ImageQueryService.View view(Row r) {
        return new ImageQueryService.View(r.state(),"READY".equals(r.state())?r.ref().toString():null,r.expiresMs());
    }

    /** 删除先到也占据命令号，原请求重试不重建引用。 */
    ImageQueryService.View store(PersonalIdentity p,UUID command,String pin,String hash,long ttl,long limit) {
        boolean deleting=hash==null;
        return locked(p,now -> {
            var prior=sql.find(p,command,null);
            if(prior!=null) {
                if(deleting) {
                    sql.remove(p,command);
                    return new ImageQueryService.View("DELETED",null,prior.expiresMs());
                }
                if(prior.state().equals("READY") && (!hash.equals(prior.patternHash()) || !pin.equals(prior.pin())))
                    throw conflict();
                return view(prior);
            }
            if(!sql.available(p,deleting)) throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
            if(!deleting && now>=limit) throw denied();
            var row=deleting?new Row(UUID.randomUUID(),"DELETED","","",now)
                    :new Row(UUID.randomUUID(),"READY",pin,hash,Math.min(limit,now+ttl));
            sql.insert(p,command,row);
            return view(row);
        });
    }

    ImageQueryService.View read(PersonalIdentity p,UUID command,String pin) {
        var row=locked(p,now -> sql.find(p,command,null));
        if(row==null || ("READY".equals(row.state()) && !pin.equals(row.pin()))) throw missing();
        return view(row);
    }

    String resolve(PersonalIdentity p,UUID ref,String pin) {
        var row=locked(p,now -> sql.find(p,null,ref));
        if(row==null || !"READY".equals(row.state()) || !pin.equals(row.pin())) throw missing();
        return row.patternHash();
    }

    List<PersonalIdentity> sweep() { return locked(null,now -> sql.owners(scope)); }

    void revoke(PersonalIdentity p) { locked(p,now -> sql.remove(p,null)); }
}
