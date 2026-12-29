package com.recsys.user;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PreferenceAuthority;
import com.recsys.common.personal.Preferences;
import com.recsys.common.personal.Preferences.*;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import com.recsys.user.persistence.mapper.PreferenceMapper.Head;
import com.recsys.user.persistence.mapper.PreferenceMapper.Mutation;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** 授权绑定、规则、版本、原号回执和待发通知由用户域主库共同裁决。 */
@Service
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public class PreferenceService implements PreferenceAuthority {
    private final PreferenceMapper mapper;
    private final TransactionTemplate tx;
    private final String scope;
    private final boolean writes;

    public PreferenceService(PreferenceMapper mapper,@Qualifier("dataSource") DataSource db,
                             @Value("${recsys.integration.scope:}") String scope,@Value("${recsys.personal.preference-writes:false}") boolean writes) {
        if(!scope.matches("[A-Za-z0-9_-]{1,48}")) throw new IllegalArgumentException("本人授权范围未配置");
        this.mapper=mapper;
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(db));
        this.tx.setTimeout(5);
        this.scope=scope;
        this.writes=writes;
    }

    /** 绑定不存在或已经撤销时也留审计，拒绝发生在审计提交之后。 */
    private <T> T authorized(PersonalIdentity p,String operation,boolean write,Function<Head,T> work) {
        if(p==null || !p.scope().equals(scope)) throw denied();
        T result=tx.execute(status->{
            var head=mapper.head(p,write);
            affected(mapper.audit(p,operation,head!=null));
            return head==null?null:work.apply(head);
        });
        if(result==null) throw denied();
        return result;
    }

    /** 不截断硬屏蔽列表，超限或损坏时拒绝返回部分规则。 */
    @Override public Snapshot read(PersonalIdentity p) {
        return authorized(p,"READ",false,h->{
            var rules=mapper.live(p,Preferences.LIMIT+1).stream().map(r->new Rule(UUID.fromString(r.ruleId()),
                    Kind.valueOf(r.kind()),r.targetId(),r.permille(),r.expiresMs(),r.version())).toList();
            return new Snapshot(h.userId(),h.revision(),writes&&h.writeRules(),h.measure(),h.sessions(),rules);
        });
    }

    /** 同号重放优先于版本冲突和停写判定。无资格的调用仍在命令查重前拒绝。 */
    @Override public Receipt change(PersonalIdentity p,Change c) {
        return authorized(p,c.kind().name(),true,h->{
            var prior=receipt(p,c.commandId());
            if(prior.isPresent()) {
                if(!prior.get().intent().equals(c.intent())) throw conflict();
                return prior.get();
            }
            if(!writes || !h.writeRules()) throw denied();
            if(c.expectedVersion()!=h.revision()) throw conflict();
            long version=Math.addExact(h.revision(),1);
            mapper.expire(p,version);
            boolean revoke=c.kind()==Kind.REVOKE;
            boolean hard=c.kind()==Kind.BLOCK_ITEM;
            String target=revoke?null:c.kind()==Kind.LESS_CATEGORY?c.category():c.itemId().toString();
            var rules=mapper.live(p,Preferences.LIMIT+1);
            var existing=rules.stream().filter(r->revoke?r.ruleId().equals(c.ruleId().toString()):
                    r.kind().equals(c.kind().name()) && r.targetId().equals(target)).findFirst();
            if(existing.isEmpty() && (revoke || rules.size()>=Preferences.LIMIT)) throw conflict();
            UUID id=existing.map(r->UUID.fromString(r.ruleId())).orElseGet(UUID::randomUUID);
            var m=new Mutation(p,c.commandId().toString(),c.intent(),c.kind().name(),id.toString(),target,
                    hard?0:h.softPermille(),hard?h.blockTtlSeconds():h.softTtlSeconds(),version,UUID.randomUUID().toString());
            affected(revoke?mapper.revoke(m):existing.isPresent()?mapper.renew(m):mapper.insert(m));
            affected(mapper.advance(m));
            affected(mapper.record(m));
            affected(mapper.emit(m));
            return new Receipt(c.commandId(),c.intent(),c.kind(),id,version);
        });
    }

    /** 只允许当前受权来源回查本人的命令。 */
    @Override public Optional<Receipt> find(PersonalIdentity p,UUID id) {
        return authorized(p,"RECEIPT",false,h->receipt(p,id));
    }

    private Optional<Receipt> receipt(PersonalIdentity p,UUID id) {
        var row=mapper.receipt(p,id.toString());
        return Optional.ofNullable(row).map(r->new Receipt(id,r.intent(),Kind.valueOf(r.kind()),
                UUID.fromString(r.ruleId()),r.version()));
    }

    private static void affected(int count) {
        if(count!=1) throw new PublicErrorException(ErrorCode.SERVICE_UNAVAILABLE);
    }
    private static PublicErrorException denied() { return new PublicErrorException(ErrorCode.FORBIDDEN); }
    private static PublicErrorException conflict() { return new PublicErrorException(ErrorCode.CONFLICT); }
}
