package com.recsys.ad.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.common.error.PublicErrorException;
import org.springframework.dao.DataAccessException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;

import java.util.*;
import java.util.concurrent.*;

import static com.recsys.ad.trade.FinanceLedger.*;
import static com.recsys.ad.trade.IsolatedChannel.Simulation.*;
import static com.recsys.ad.trade.PilotStore.digest;

/** 只运行 IsolatedChannel，外部支付、凭据和共享数据库均不参与。 */
public final class Batch2FinanceHost {
    final ObjectMapper json=new ObjectMapper();
    String tag;
    PilotFixture f;
    final long id=7;
    PostgreSQLContainer<?> source;

    /** 每个场景独占数据库，按运行标签追踪，复用正式建表脚本和沙箱服务。 */
    public static void main(String[] args) throws Exception {
        var host=new Batch2FinanceHost();
        host.tag=args[2];
        try(var db=host.database()) {
            host.source=db;
            PilotFixture.install(db);
            host.f=new PilotFixture(db);
            switch (args[0]) {
                case "45/approve" -> host.approve();
                case "45/dispatch" -> host.dispatch();
                case "45/daily" -> host.daily();
                case "45/asymmetric" -> host.asymmetric();
                default -> throw new IllegalArgumentException();
            }
        }
    }

    PostgreSQLContainer<?> database() {
        var db=new PostgreSQLContainer<>("postgres:16-alpine");
        db.withLabel("recsys.batch2.ad",tag).start();
        return db;
    }

    void emit(String stage,PilotFixture lab,Object... pairs) throws Exception {
        var data=new LinkedHashMap<String,Object>();
        data.put("target",tag);
        data.put("scope",lab.scope);
        data.put("system",lab.jdbc.queryForObject("SELECT system_identifier::text FROM pg_control_system()",String.class));
        data.put("balance",lab.balance());
        for (int i=0;i<pairs.length;i+=2) data.put((String)pairs[i],pairs[i+1]);
        for (var table:List.of("account","command","journal","movement","dispatch","statement","result","report")) {
            var schema=Set.of("result","report").contains(table)?"isolated_channel_v1":"finance_v1";
            data.put(table,lab.jdbc.queryForList("SELECT * FROM "+schema+"."+table+" WHERE scope=? ORDER BY 2,3",lab.scope));
        }
        System.out.println("BATCH2 "+json.writeValueAsString(List.of(stage,data)));
    }

    String rejection(Runnable op) {
        try {op.run();return "ACCEPTED";}
        catch(PublicErrorException denied) {return denied.getMessage();}
    }

    void approve() throws Exception {
        f.account(8);
        emit("ready",f);
        var svc=f.funds;
        var body=f.make(Action.TOP_UP,"90",null);
        UUID key=UUID.randomUUID();
        var maker=f.maker;
        var reviewer=f.reviewer;
        var rejects=new LinkedHashMap<String,String>();
        rejects.put("read",rejection(()->svc.submit(id,f.reader,key,body)));
        rejects.put("cross",rejection(()->svc.submit(8,maker,key,body)));
        var r=svc.submit(id,maker,key,body);
        var retry=svc.submit(id,maker,key,body);
        rejects.put("intent",rejection(()->svc.submit(id,maker,key,f.make(Action.TOP_UP,"3",null))));
        var self=new Operator(maker.principalHash(),Role.REVIEWER);
        rejects.put("self",rejection(()->svc.submit(id,self,UUID.randomUUID(),f.review(r,true))));
        var changed=new Request(Action.APPROVE,id,"91","CNY",null,1,"CHECK",key,r.conditionSha());
        rejects.put("amount",rejection(()->svc.submit(id,reviewer,UUID.randomUUID(),changed)));
        var more=f.apply(Action.TOP_UP,"1",null);
        rejects.put("version",rejection(()->f.approve(r)));
        f.jdbc.update("UPDATE finance_v1.account SET creating=false WHERE scope=?",f.scope);
        rejects.put("creating",rejection(()->f.approve(more)));
        for(var original:List.of(more,r)) svc.submit(id,reviewer,UUID.randomUUID(),f.review(original,false));
        f.jdbc.update("UPDATE finance_v1.account SET creating=true,delivering=false WHERE scope=?",f.scope);
        var top=f.topUp("100");
        String hold=UUID.randomUUID().toString();
        Runnable reserve=()->f.store.tx.executeWithoutResult(t->f.ledger.reserve(f.ledger.lock(id),hold,9000000,f.time.get()));
        rejects.put("delivering",rejection(reserve));
        f.jdbc.update("UPDATE finance_v1.account SET delivering=true WHERE scope=?",f.scope);
        reserve.run();
        f.store.tx.executeWithoutResult(t->f.ledger.settle(f.ledger.lock(id),hold,9000000,true,digest("visible"),f.time.get()));
        var refund=f.apply(Action.REFUND,"20",top.commandId().toString());
        f.approve(refund);
        svc.dispatch(id,refund.commandId());
        int d=day(f.time.get());
        f.time.set(end(d));
        svc.closeDay(id,d);
        rejects.put("wrong",rejection(()->f.apply(Action.REVERSE,"9","ad:"+UUID.randomUUID())));
        var reversal=f.apply(Action.REVERSE,"9","ad:"+hold);
        f.approve(reversal);
        rejects.put("repeat",rejection(()->f.apply(Action.REVERSE,"9","ad:"+hold)));
        f.time.set(end(d+1));
        svc.closeDay(id,d+1);
        emit("observed",f,"rejects",rejects,"submitted",r,"replay",retry);
    }

    void dispatch() throws Exception {
        var top=f.apply(Action.TOP_UP,"100",null);
        var key=top.commandId();
        f.approve(top);
        emit("ready",f,"key",key);
        var unknown=f.funds.dispatch(id,key,LOSE_ACK);
        emit("fault",f,"fault","ACK_LOST","effective",unknown.state()==State.UNKNOWN,"receipt",unknown);
        f.jdbc.update("UPDATE finance_v1.account SET dispatching=false WHERE scope=?",f.scope);
        emit("observed",f,"query",f.funds.get(id,f.reader,key));
        var receipts=new ArrayList<>();
        try(var pool=Executors.newFixedThreadPool(7)) {
            var attempts=new ArrayList<Future<Receipt>>();
            var gate=new CyclicBarrier(7);
            for(int i=0;i<7;i++) attempts.add(pool.submit(()->{
                gate.await(10,TimeUnit.SECONDS);
                return f.funds.dispatch(id,key,DECLINE);
            }));
            for(var future:attempts) receipts.add(future.get(20,TimeUnit.SECONDS));
        }
        emit("disabled",f,"effective",f.funds.get(id,f.reader,key).state()==State.UNKNOWN,"receipts",receipts);
        f.jdbc.update("UPDATE finance_v1.account SET dispatching=true WHERE scope=?",f.scope);
        var accepted=new ArrayList<Receipt>();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CyclicBarrier(2);
            Callable<Receipt> compete=()->{
                gate.await(10,TimeUnit.SECONDS);
                try {return f.apply(Action.REFUND,"100",key.toString());}
                catch(PublicErrorException conflict){return null;}
            };
            for(var result:pool.invokeAll(List.of(compete,compete),15,TimeUnit.SECONDS)) accepted.add(result.get());
        }
        var refund=accepted.stream().filter(Objects::nonNull).findFirst().orElseThrow();
        f.approve(refund);
        var declined=f.funds.dispatch(id,refund.commandId(),DECLINE);
        var fresh=f.apply(Action.TOP_UP,"7",null);
        f.approve(fresh);
        f.jdbc.execute("ALTER TABLE finance_v1.movement ADD CONSTRAINT stop_post CHECK(kind<>'TOP_UP') NOT VALID");
        State rollback=null;
        try {f.funds.dispatch(id,fresh.commandId());}
        catch(DataAccessException stopped){rollback=f.funds.get(id,f.reader,fresh.commandId()).state();}
        finally {f.jdbc.execute("ALTER TABLE finance_v1.movement DROP CONSTRAINT stop_post");}
        var recovered=f.funds.dispatch(id,fresh.commandId());
        emit("recovered",f,"healthy",recovered.state()==State.POSTED,"rollback",rollback,"refunds",accepted,
             "declined",declined,"retried",recovered);
    }

    void daily() throws Exception {
        var top=f.apply(Action.TOP_UP,"15",null);
        f.approve(top);
        for (long i=1;i<=50;i++) f.account(id+i);
        emit("ready",f,"key",top.commandId());
        var done=f.funds.dispatch(id,top.commandId(),MISSING_REPORT);
        int d=day(f.time.get());
        f.time.set(end(d));
        emit("fault",f,"fault","REPORT_MISSING","effective",done.state()==State.POSTED
             && f.jdbc.queryForObject("SELECT count(*) FROM isolated_channel_v1.report",Integer.class)==0);
        var first=f.funds.reconcile(0,50);
        var next=f.funds.reconcile(first.cursor(),50);
        var skip=rejection(()->f.funds.closeDay(id,d+1));
        emit("observed",f,"first",first,"next",next,"skip",skip);
        f.channel.exportLine(id,top.commandId().toString());
        f.channel.exportLine(id,top.commandId().toString());
        emit("disabled",f,"effective",f.jdbc.queryForObject("SELECT count(*) FROM isolated_channel_v1.report",Integer.class)==0);
        var repair=f.funds.reconcile(0,50);
        var closed=f.funds.closeDay(id,d);
        var retry=f.funds.closeDay(id,d);
        emit("recovered",f,"healthy",closed.state().equals("CLOSED"),"repair",repair,"closed",closed,"retry",retry);
    }

    /** 两份不同时间点的物理备份，独立按 schema 恢复，不能由凭证生成渠道证明。 */
    byte[] backup(String schema) throws Exception {
        String path="/tmp/"+schema+".dump";
        var dump=source.execInContainer("pg_dump","-U",source.getUsername(),"-Fc","-n",schema,"-f",path,source.getDatabaseName());
        if(dump.getExitCode()!=0) throw new IllegalStateException(dump.getStderr());
        return source.copyFileFromContainer(path,s->s.readAllBytes());
    }

    /** 渠道触发器依赖账本的 guard 函数，快照采集顺序与还原顺序必须分开。 */
    void restore(PostgreSQLContainer<?> target,String schema,byte[] archive) throws Exception {
        String path="/tmp/"+schema+".dump";
        target.copyFileToContainer(Transferable.of(archive),path);
        var load=target.execInContainer("pg_restore","-U",target.getUsername(),"--exit-on-error","-d",target.getDatabaseName(),path);
        if(load.getExitCode()!=0) throw new IllegalStateException(load.getStderr());
    }

    PilotFixture freeze(PostgreSQLContainer<?> target) throws Exception {
        var copy=new PilotFixture(target,f.scope);
        copy.jdbc.update("UPDATE finance_v1.account SET creating=false,dispatching=false,delivering=false WHERE scope=?",f.scope);
        return copy;
    }

    void asymmetric() throws Exception {
        var paid=f.apply(Action.TOP_UP,"12",null);
        f.approve(paid);
        var unsent=f.apply(Action.TOP_UP,"3",null);
        f.approve(unsent);
        emit("ready",f,"paid",paid.commandId(),"unsent",unsent.commandId());
        try(var newerChannel=database();var newerBook=database()) {
            restore(newerChannel,"finance_v1",backup("finance_v1"));
            byte[] earlierChannel=backup("isolated_channel_v1");
            var lost=f.funds.dispatch(id,paid.commandId(),LOSE_ACK);
            restore(newerChannel,"isolated_channel_v1",backup("isolated_channel_v1"));
            var copy=freeze(newerChannel);
            emit("fault",copy,"fault","RESTORE_SKEW","effective",lost.state()==State.UNKNOWN,
                 "lost",lost,"original",f.balance());
            copy.funds.drain(10);
            copy.time.addAndGet(65000);
            int retry=copy.funds.drain(10);
            int d=day(f.time.get());
            copy.time.set(end(d));
            var open=copy.funds.closeDay(id,d);
            emit("observed",copy,"retry",retry,"blocked",open);
            f.funds.dispatch(id,paid.commandId());
            f.funds.dispatch(id,unsent.commandId(),DECLINE);
            restore(newerBook,"finance_v1",backup("finance_v1"));
            restore(newerBook,"isolated_channel_v1",earlierChannel);
            var reverse=freeze(newerBook);
            reverse.time.set(end(d));
            var blocked=reverse.funds.closeDay(id,d);
            var gaps=reverse.jdbc.queryForList("SELECT command_id,state FROM finance_v1.command WHERE target IS NULL");
            // 仅渠道领先且已核对原回执的副本恢复派发，反向错位的副本仍冻结。
            copy.jdbc.update("UPDATE finance_v1.account SET dispatching=true WHERE scope=?",f.scope);
            emit("disabled",copy,"effective",!copy.balance().dispatching(),
                 "reverse",Map.of("blocked",blocked,"gaps",gaps,"balance",reverse.balance(),
                 "result",reverse.jdbc.queryForList("SELECT * FROM isolated_channel_v1.result"),
                 "journal",reverse.jdbc.queryForList("SELECT * FROM finance_v1.journal")));
            copy.funds.drain(10);
            copy.funds.closeDay(id,d);
            copy.time.set(end(d+1));
            var last=copy.funds.closeDay(id,d+1);
            emit("recovered",copy,"healthy",last.state().equals("CLOSED"));
        }
    }

    /** 联合恢复中的试点资格另账。仅推进沙箱时钟，不更新既有资格和原日。 */
    public static final class CrossDay {
        final DeliveryLab lab;
        final com.recsys.common.ad.pilot.PilotDelivery.Delivery issued;
        final int originalDay;
        PilotFixture current;

        public CrossDay(PostgreSQLContainer<?> db) throws Exception {
            DeliveryLab.install(db,"ad-pilot/V003__conversion.sql");
            lab=new DeliveryLab(db,com.recsys.common.ad.pilot.CampaignBook.Charge.CPM,false,20);
            current=lab.f;
            originalDay=day(current.time.get());
            current.time.set(end(originalDay)-30000);
            lab.context=new com.recsys.common.ad.pilot.PilotDelivery.Context(lab.context.items(),current.time.get()+600000);
            issued=lab.issue(UUID.randomUUID());
            if(issued.qualificationRef()==null) throw new IllegalStateException("未签发跨日资格");
        }

        Extension extension;
        public void extend() throws Exception {extension=new Extension(current);}
        public void replayExtension() {if(extension!=null) extension.replay(current);}
        public Map<String,Object> extension(boolean expected) {
            return extension==null?Map.of():expected?extension.expected():extension.read(current);
        }

        public void connect(PostgreSQLContainer<?> db) throws Exception {
            current=new PilotFixture(db,lab.f.scope);
        }

        public Map<String,Object> expected() {
            return Map.of("ref",issued.qualificationRef(),"amount",2000000,"budgetDay",originalDay,
                          "postingDay",originalDay+1,"state","CHARGED");
        }

        public Map<String,Object> read() {
            return current.jdbc.queryForMap("SELECT q.ref,q.amount,q.day_id AS \"budgetDay\",q.state,j.day_id AS \"postingDay\" "
                +"FROM ad_pilot_v1.qualification q LEFT JOIN finance_v1.journal j ON j.entry_id=q.settlement AND j.scope=q.scope WHERE q.ref=?",
                issued.qualificationRef().toString());
        }

        public Object finish() {
            var start=Map.of("atMs",System.currentTimeMillis(),"qualification",read());
            current.time.set(end(originalDay)+1500);
            var frozen=Map.of("atMs",System.currentTimeMillis(),"held",current.balance().held(),"clock",current.time.get());
            var payments=new PilotSettlement(current.store,new CampaignProjection(current.store,lab.c.source),current.time::get);
            var owner=new PilotDeliveryService(payments,new com.recsys.ad.AdMixer(lab.props),
                (u,k,m,f,t)->{throw new IllegalStateException("不可重新拍卖");},null);
            var restored=Map.of("atMs",System.currentTimeMillis(),"state",owner.operation(lab.user,issued.operationId()).status());
            var receipt=owner.receive(lab.user,UUID.randomUUID(),lab.proof(issued,com.recsys.common.ad.pilot.PilotDelivery.Kind.VISIBLE));
            if(!receipt.accepted()) throw new IllegalStateException("跨日核对失败");
            return Map.of("name","midnight","trigger",start,"observed",frozen,"disabled",restored,"recovered",
                Map.of("atMs",System.currentTimeMillis(),"qualification",read()));
        }
    }
    /** 增量恢复单独保留首分、独立阴性与渠道已收但本地未知的充值。 */
    public static final class Extension {
        final String trial=UUID.randomUUID().toString(),model=digest(trial);
        final String subject=digest("trial-user");
        final UUID command;
        final TrialAssignmentService.Candidate candidate;
        final TrialAssignmentService.Observation outcome;
        final boolean treatment,validation;

        public Extension(PilotFixture f) throws Exception {
            long now=f.ledger.sql.now();
            f.jdbc.update("""
                INSERT INTO ad_trial_v1.policy(scope,trial,source,advertiser_id,objective,outcome_source,approval,traffic,
                salt,model_sha,start_ms,end_ms,horizon_ms,treatment_bps,validation_bps,tolerance_bps,minimum_arm,
                admission,observation,review)
                VALUES(?,?, 'app',7,'visit','independent','test','ISOLATED',?,?,?,?,1000,5000,5000,500,200,true,true,true)
                """,f.scope,trial,digest("salt"),model,now-1000,now+300000);
            candidate=new TrialAssignmentService.Candidate(trial,"app",7,subject,UUID.randomUUID(),18,digest("slot"),model,22000);
            var service=new TrialAssignmentService(f.store);
            var a=service.enter(candidate);
            if(a.arm()==TrialAssignmentService.Arm.UNKNOWN) throw new IllegalStateException();
            treatment=a.arm()==TrialAssignmentService.Arm.TREATMENT;
            validation=a.validation();
            var top=f.apply(Action.TOP_UP,"7",null);
            command=top.commandId();
            f.approve(top);
            if(f.funds.dispatch(7,command,LOSE_ACK).state()!=State.UNKNOWN) throw new IllegalStateException();
            outcome=new TrialAssignmentService.Observation(trial,subject,UUID.randomUUID(),false,null,a.matureMs(),digest("no-visit"));
            Thread.sleep(Math.max(0,10+a.matureMs()-f.ledger.sql.now()));
            service.observe("independent",7,"visit",outcome);
        }

        public void replay(PilotFixture f) {
            var service=new TrialAssignmentService(f.store);
            if((service.enter(candidate).arm()==TrialAssignmentService.Arm.TREATMENT)!=treatment) throw new IllegalStateException();
            service.observe("independent",7,"visit",outcome);
            if(f.funds.dispatch(7,command).state()!=State.POSTED) throw new IllegalStateException();
        }

        public Map<String,Object> expected() {
            return Map.of("trial",trial,"score",22000,"treatment",treatment,"validation",validation,"result",false,
                "command",command.toString(),"state","POSTED","amount",7000000,"channel",true,"journal",true);
        }

        public Map<String,Object> read(PilotFixture f) {
            return f.jdbc.queryForMap("""
                SELECT p.trial,p.score_ppm AS score,p.treatment,p.validation,y.result,c.command_id AS command,c.state,c.amount,
                       (r.success AND r.amount=c.amount AND r.condition_sha=c.condition_sha) AS channel,
                       CASE WHEN j.entry_id IS NULL THEN false WHEN j.amount=c.amount AND j.proof=r.proof THEN true END AS journal
                FROM ad_trial_v1.participant p JOIN ad_trial_v1.outcome y USING(scope,trial,subject)
                JOIN ad_trial_v1.opportunity o USING(scope,trial,subject)
                JOIN finance_v1.command c USING(scope)
                JOIN isolated_channel_v1.result r ON r.command_id=c.command_id AND r.scope=c.scope AND r.advertiser_id=c.advertiser_id
                LEFT JOIN finance_v1.journal j ON j.entry_id=c.command_id AND j.scope=c.scope AND j.advertiser_id=c.advertiser_id
                WHERE p.scope=? AND p.trial=? AND p.subject=? AND o.operation_id=? AND y.observation_id=? AND c.command_id=?
                """,f.scope,trial,subject,candidate.id().toString(),outcome.id().toString(),command.toString());
        }
    }
}
