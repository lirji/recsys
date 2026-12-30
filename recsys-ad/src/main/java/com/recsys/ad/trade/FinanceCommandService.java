package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.FinanceMapper;
import com.recsys.ad.persistence.model.FinanceRows.*;
import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.util.*;
import java.util.function.LongSupplier;

import static com.recsys.ad.trade.FinanceLedger.*;
import static com.recsys.ad.trade.PilotStore.*;

/** 演练资金命令。申请、复核、独立渠道和入账各自持有原号，只有账户行内能改变金额。 */
public final class FinanceCommandService {
    private final PilotStore store;
    private final FinanceLedger ledger;
    private final FinanceMapper sql;
    private final IsolatedChannel channel;
    private final LongSupplier clock;

    /** 固定以投放库时间记账和判定日切。 */
    public FinanceCommandService(PilotStore store,IsolatedChannel channel) {
        this(store,channel,store.sessions.getMapper(FinanceMapper.class)::now);
    }

    FinanceCommandService(PilotStore store,IsolatedChannel channel,LongSupplier clock) {
        this.store=store;
        this.channel=channel;
        this.clock=clock;
        ledger=new FinanceLedger(store);
        sql=ledger.sql;
    }

    /** 身份和角色由服务端重新解析，复核拒绝本人、换额、改期、变更原交易或过期条件。 */
    public Receipt submit(long advertiserId,Operator op,UUID id,Request r) {
        input(id!=null && r!=null && r.action()!=null && r.accountId()==advertiserId && "CNY".equals(r.currency())
                && r.expectedVersion()>=0 && r.reasonCode()!=null && r.reasonCode().matches("[A-Z][A-Z0-9_]{1,47}"));
        long amount=parse(r.amount());
        boolean review=r.action()==Action.APPROVE || r.action()==Action.REJECT;
        operator(op);
        require(op.role()==(review?Role.REVIEWER:Role.MAKER));
        input(review?r.targetCommandId()!=null && hash(r.conditionSha()) && !id.equals(r.targetCommandId()):
                r.targetCommandId()==null && r.conditionSha()==null);
        String intent=digest(List.of("fund-v1",store.scope,advertiserId,id,op,r));
        return store.tx.execute(tx->{
            var a=ledger.lock(advertiserId);
            var prior=sql.command(a.key(),id.toString());
            if(prior!=null) {
                match(intent.equals(prior.intent()));
                return receipt(prior,op);
            }
            match(a.version()==r.expectedVersion());
            require(a.creating() || r.action()==Action.REJECT);
            long now=clock.getAsLong();
            var cmd=new Command(a.scope(),advertiserId,id.toString(),intent,op.principalHash(),r.action().name(),
                    amount,r.originalRef(),r.reasonCode(),r.expectedVersion(),review?r.conditionSha():digest(List.of(
                    "condition-v1",a.key(),a.version()+1,r.action(),amount,Objects.toString(r.originalRef(),""),
                    r.reasonCode(),id,op.principalHash())),review?r.targetCommandId().toString():null,
                    review?"APPLIED":"REVIEW",now,now);
            if(review) decide(a,cmd,r.action()==Action.APPROVE,now);
            else request(a,cmd,now);
            changed(sql.insert(cmd));
            return receipt(cmd,op);
        });
    }

    private void request(Account a,Command c,long now) {
        boolean refund="REFUND".equals(c.action());
        if("TOP_UP".equals(c.action())) input(c.original()==null);
        else {
            input(key(c.original()));
            Posting original=sql.entry(a.key(),c.original());
            require(original!=null && original.kind().equals(refund?"TOP_UP":"CHARGE"));
            long remaining=original.amount()-sql.allocated(a.key(),original.entryId());
            match(c.amount()<=remaining && (refund || c.amount()==original.amount()));
        }
        // 退款申请先占可退额和可用余额，充值与冲正在途不抵扣广告冻结。
        if(refund) match(a.available()>=c.amount());
        ledger.move(a,c.commandId(),"REQUEST",0,0,refund?c.amount():0,refund?0:c.amount(),now);
    }

    private void decide(Account a,Command review,boolean approve,long now) {
        Command c=sql.command(a.key(),review.target());
        require(c!=null && !c.actor().equals(review.actor()));
        match(c.state().equals("REVIEW") && c.amount()==review.amount() && Objects.equals(c.original(),review.original())
                && c.conditionSha().equals(review.conditionSha()));
        if(!approve) {
            release(a,c,"REJECTED",now);
            changed(sql.transition(c,"REJECTED",now));
            return;
        }
        match(a.version()==c.expectedVersion()+1);
        if("REVERSE".equals(c.action())) {
            ledger.post(a,c.commandId(),c.action(),c.amount(),c.original(),review.intent(),now);
            changed(sql.transition(c,"POSTED",now));
        } else {
            changed(sql.transition(c,"QUEUED",now));
            changed(sql.enqueue(c));
        }
    }

    private void release(Account a,Command c,String kind,long now) {
        boolean refund="REFUND".equals(c.action());
        ledger.move(a,c.commandId(),kind,0,0,refund?-c.amount():0,refund?0:-c.amount(),now);
    }

    /** 原号查询优先于发送。关下发后仍允许查询和结清已成功交易。 */
    public Receipt dispatch(long advertiserId,UUID command) {
        return dispatch(advertiserId,command,IsolatedChannel.Simulation.OK);
    }

    Receipt dispatch(long advertiserId,UUID id,IsolatedChannel.Simulation mode) {
        var attempt=store.tx.execute(tx->{
            var a=ledger.lock(advertiserId);
            var c=sql.command(a.key(),id.toString());
            require(c!=null && c.target()==null);
            if(terminal(c)) return new Attempt(c,false);
            match("QUEUED".equals(c.state()) || "UNKNOWN".equals(c.state()));
            // 账本可能恢复到渠道执行前。停发时仍按原号查询，未找到回执就保留排队状态。
            long now=clock.getAsLong();
            changed(sql.attempt(c,now));
            if(a.dispatching() && "QUEUED".equals(c.state())) changed(sql.transition(c,"UNKNOWN",now));
            return new Attempt(sql.command(a.key(),id.toString()),a.dispatching());
        });
        Command c=Objects.requireNonNull(attempt).row();
        if(terminal(c)) return receipt(c,null);
        var r=channel.query(c);
        if(r==null && attempt.canSend()) r=channel.send(c,mode);
        if(r==null) return receipt(c,null);
        return settle(c,r);
    }

    private Receipt settle(Command expected,Channel r) {
        return store.tx.execute(tx->{
            var a=ledger.lock(expected.advertiserId());
            var c=sql.command(a.key(),expected.commandId());
            IsolatedChannel.verify(c,r);
            if(terminal(c)) {
                match(c.state().equals(r.success()?"POSTED":"DECLINED"));
                return receipt(c,null);
            }
            // 停发回查只允许凭已核验的同号渠道结果直接结清恢复点上的排队命令。
            match(("UNKNOWN".equals(c.state()) || "QUEUED".equals(c.state())) && c.intent().equals(expected.intent()));
            long now=clock.getAsLong();
            if(r.success()) ledger.post(a,c.commandId(),c.action(),c.amount(),c.original(),r.proof(),now);
            else release(a,c,"DECLINED",now);
            changed(sql.transition(c,r.success()?"POSTED":"DECLINED",now));
            changed(sql.finish(c));
            return receipt(sql.command(a.key(),c.commandId()),null);
        });
    }

    private record Attempt(Command row,boolean canSend) {}
    private static boolean terminal(Command c) {return "POSTED".equals(c.state()) || "DECLINED".equals(c.state());}

    /** 有界拉取，同号允许多执行器竞争，故障项保留在途并退避。返回实际完成数。 */
    public int drain(int limit) {
        input(limit>0 && limit<=100);
        int done=0;
        for(var row:sql.pending(store.scope,clock.getAsLong(),limit)) {
            try {
                var state=dispatch(row.advertiserId(),UUID.fromString(row.commandId())).state();
                if(state==State.POSTED || state==State.DECLINED) done++;
            } catch(PublicErrorException | org.springframework.dao.DataAccessException unavailable) {
                // 留存原申请与未决渠道号，当前账户不能使其他账户饿死。
            }
        }
        return done;
    }

    record Closing(long cursor,int closed,int pending) {}

    /** 每次每户只算最早未结日。轮转游标防止一组待补渠道回单的账户阻塞后续账户。 */
    Closing reconcile(long after,int limit) {
        input(after>=0 && limit>0 && limit<=50);
        var due=sql.dueDays(store.scope,day(clock.getAsLong()),after,limit);
        int closed=0;
        for(var row:due) {
            try {
                if("CLOSED".equals(closeDay(row.advertiserId(),row.dayId()).state())) closed++;
            } catch(PublicErrorException | org.springframework.dao.DataAccessException pending) {
                // 原账期保留，下一轮由账户行锁重新核实；不跨越异常日期。
            }
        }
        return new Closing(due.size()<limit?0:due.getLast().advertiserId(),closed,due.size()-closed);
    }

    /** 只允许按顺序关闭已经结束的上海自然日。保留差异并允许补交文件后重算。 */
    public Statement closeDay(long advertiserId,int day) {
        input(day>0 && day<=1000000);
        return store.tx.execute(tx->{
            var a=ledger.lock(advertiserId);
            long now=clock.getAsLong();
            var existing=sql.period(a.key(),day);
            if(existing!=null && existing.state().equals("CLOSED")) return view(existing);
            match(now>=end(day) && day==(a.closedDay()==null?a.firstDay():a.closedDay()+1));
            long opening=a.closedDay()==null?0:sql.period(a.key(),a.closedDay()).closing();
            Totals totals=sql.totals(a.key(),day,end(day));
            long net=Math.subtractExact(totals.inflow(),totals.outflow());
            long gap=Math.subtractExact(net,totals.movement());
            long unmatched=totals.unmatched()+(totals.balanceGap()==0?0:1);
            long closing=Math.addExact(opening,net);
            var p=new Period(a.scope(),advertiserId,day,opening,totals.inflow(),totals.outflow(),closing,gap,unmatched,
                    gap==0 && unmatched==0 && closing>=0?"CLOSED":"OPEN",
                    digest(List.of("daily-v1",a.key(),day,a.version(),opening,totals)),now);
            changed(sql.statement(p));
            if(p.state().equals("CLOSED")) changed(sql.close(p));
            return view(p);
        });
    }

    /** 仅输出本账户的脱敏读模型。 */
    public Balance balance(long advertiserId,Operator op) {
        operator(op);
        var a=sql.balance(ledger.keyOf(advertiserId));
        require(a!=null);
        return new Balance(advertiserId,"CNY","ISOLATED",a.version(),money(a.available()),money(a.held()),
                money(a.posted()),money(a.refunding()),money(a.incoming()),a.closedDay()==null?null:date(a.closedDay()),
                a.creating(),a.dispatching(),a.delivering());
    }

    /** 同号回查不触发渠道、审批或入账。 */
    public Receipt get(long advertiserId,Operator op,UUID id) {
        operator(op);
        input(id!=null);
        var c=sql.command(ledger.keyOf(advertiserId),id.toString());
        if(c==null) throw new PublicErrorException(ErrorCode.NOT_FOUND);
        return receipt(c,op);
    }

    /** 命令按编号游标分页，主体只看到本人标记。 */
    public Page<Receipt> commands(long advertiserId,Operator op,String cursor,int limit) {
        operator(op);
        input(limit>0 && limit<=100 && (cursor==null || cursor.matches("[0-9a-f-]{36}")));
        var list=sql.commands(ledger.keyOf(advertiserId),cursor==null?"":cursor,limit+1);
        return new Page<>(list.stream().limit(limit).map(c->receipt(c,op)).toList(),
                list.size()>limit?list.get(limit-1).commandId():null);
    }

    /** 查询凭证不返回原始渠道记录和主体。 */
    public Page<Entry> entries(long advertiserId,Operator op,String cursor,int limit) {
        operator(op);
        var rows=sql.entries(ledger.keyOf(advertiserId),cursor(cursor,limit,Long.MAX_VALUE),limit+1);
        return new Page<>(rows.stream().limit(limit).map(j->new Entry(j.entryId(),j.kind(),money(j.amount()),
                j.debit(),j.credit(),j.original(),date(j.dayId()),j.atMs(),j.version())).toList(),
                rows.size()>limit?Long.toString(rows.get(limit-1).version()):null);
    }

    /** 开放差异与已结账期同时可见。 */
    public Page<Statement> statements(long advertiserId,Operator op,String cursor,int limit) {
        operator(op);
        var rows=sql.periods(ledger.keyOf(advertiserId),(int)cursor(cursor,limit,Integer.MAX_VALUE),limit+1);
        return new Page<>(rows.stream().limit(limit).map(FinanceCommandService::view).toList(),
                rows.size()>limit?Integer.toString(rows.get(limit-1).dayId()):null);
    }

    private static Statement view(Period p) {
        return new Statement(date(p.dayId()),money(p.opening()),money(p.inflow()),money(p.outflow()),money(p.closing()),
                money(p.difference()),p.unmatched(),p.state(),p.checkedMs());
    }

    private static long cursor(String cursor,int limit,long max) {
        input(limit>0 && limit<=100);
        if(cursor==null) return max;
        input(cursor.matches("[1-9][0-9]{0,17}"));
        long v=Long.parseLong(cursor);
        input(v<=max);
        return v;
    }

    private static void operator(Operator op) {
        require(op!=null && hash(op.principalHash()) && op.role()!=null);
    }

    private static Receipt receipt(Command c,Operator op) {
        return new Receipt(UUID.fromString(c.commandId()),Action.valueOf(c.action()),money(c.amount()),c.original(),
                c.reason(),c.expectedVersion(),c.conditionSha(),c.target()==null?null:UUID.fromString(c.target()),
                State.valueOf(c.state()),c.submittedMs(),c.updatedMs(),op!=null && op.principalHash().equals(c.actor()));
    }
}
