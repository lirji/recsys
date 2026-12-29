package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.FinanceMapper;
import com.recsys.ad.persistence.model.FinanceRows.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.function.LongSupplier;

import static com.recsys.ad.trade.PilotStore.*;

/** 唯一可用的渠道替身。与审批和入账事务完全分离，只能以原业务号发送或回查。 */
public final class IsolatedChannel {
    enum Simulation { OK, DECLINE, MISSING_REPORT, LOSE_ACK }
    private final FinanceMapper sql;
    private final PilotStore store;
    private final LongSupplier clock;

    /** 只依赖演练库的独立表，不接受地址、卡号或支付凭据。 */
    public IsolatedChannel(PilotStore store) {
        this(store,store.sessions.getMapper(FinanceMapper.class)::now);
    }

    IsolatedChannel(PilotStore store,LongSupplier clock) {
        this.store=store;
        this.clock=clock;
        sql=store.sessions.getMapper(FinanceMapper.class);
    }

    /** 按原号查询已提交的唯一回执。 */
    Channel query(Command c) {
        require(!TransactionSynchronizationManager.isActualTransactionActive());
        return sql.result(c.key(),c.commandId());
    }

    Channel send(Command c,Simulation mode) {
        require(!TransactionSynchronizationManager.isActualTransactionActive() && store.scope.equals(c.scope()));
        long now=clock.getAsLong();
        boolean ok=mode!=Simulation.DECLINE;
        var r=new Channel(c.scope(),c.advertiserId(),c.commandId(),c.action(),c.amount(),c.conditionSha(),ok,
                proof(c,ok,now),now);
        // 业务号唯一，竞争或响应丢失后取实际胜者，绝不生成第二个渠道号。
        sql.send(r);
        var actual=query(c);
        verify(c,actual);
        if(mode!=Simulation.MISSING_REPORT && actual.success()) exportLine(c.advertiserId(),c.commandId());
        return mode==Simulation.LOSE_ACK?null:actual;
    }

    /** 从独立渠道事实补交丢失的对账行，金额永远不取自人工参数。 */
    public void exportLine(long advertiserId,String commandId) {
        var key=new Key(store.scope,advertiserId);
        var actual=sql.result(key,commandId);
        require(actual!=null && actual.success());
        sql.report(key,commandId,FinanceLedger.day(actual.atMs()));
    }

    static void verify(Command c,Channel r) {
        require(r!=null && c.key().equals(new Key(r.scope(),r.advertiserId()))
                && c.commandId().equals(r.commandId()) && c.conditionSha().equals(r.conditionSha())
                && c.action().equals(r.action()) && c.amount()==r.amount()
                && proof(c,r.success(),r.atMs()).equals(r.proof()));
    }

    private static String proof(Command c,boolean success,long at) {
        return digest(List.of("isolated-channel-v1",c.scope(),c.advertiserId(),c.commandId(),
                c.action(),c.amount(),c.conditionSha(),success,at));
    }
}
