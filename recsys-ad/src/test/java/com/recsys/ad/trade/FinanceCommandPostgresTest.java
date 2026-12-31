package com.recsys.ad.trade;

import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.images.builder.Transferable;

import java.util.*;
import java.util.concurrent.*;

import static com.recsys.ad.trade.FinanceLedger.*;
import static com.recsys.ad.trade.IsolatedChannel.Simulation.*;
import static com.recsys.ad.trade.PilotStore.digest;
import static org.junit.jupiter.api.Assertions.*;

/** 仅使用隔离账户、内部替身和可推进时钟。核对数据库最终事实而不是响应次数。 */
@Testcontainers
class FinanceCommandPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    PilotFixture f;
    FinanceCommandService service;
    long id;

    @BeforeAll static void install() throws Exception {PilotFixture.install(DB);}
    @BeforeEach void start() throws Exception {
        f=new PilotFixture(DB);
        service=f.funds;
        id=f.advertiser;
    }

    @Test void authorizationConditionBodyAndActorAreBoundEvenOnRetry() {
        var cmd=UUID.randomUUID();
        var body=f.make(Action.TOP_UP,"90",null);
        assertThrows(PublicErrorException.class,()->service.submit(id,f.reader,cmd,body));
        assertThrows(PublicErrorException.class,()->service.submit(id+1,f.maker,cmd,body));
        for(var bad:List.of("-1","1e2","1.1000001","01.1","0","1.","9000000000.1")) {
            assertThrows(PublicErrorException.class,()->f.apply(Action.TOP_UP,bad,null));
        }
        var r=service.submit(id,f.maker,cmd,body);
        assertEquals(r,service.submit(id,f.maker,cmd,body));
        assertEquals("90.000000",f.balance().incoming());
        assertEquals("0.000000",f.balance().available());
        assertThrows(PublicErrorException.class,()->service.submit(id,f.maker,cmd,f.make(Action.TOP_UP,"9",null)));
        var self=new Operator(f.maker.principalHash(),Role.REVIEWER);
        var approval=f.review(r,true);
        assertThrows(PublicErrorException.class,()->service.submit(id,self,UUID.randomUUID(),approval));
        var changed=new Request(Action.APPROVE,id,r.amount(),"CNY",null,1,"OK",cmd,digest("other"));
        assertThrows(PublicErrorException.class,()->service.submit(id,f.reviewer,UUID.randomUUID(),changed));
        var changedAmount=new Request(Action.APPROVE,id,"91","CNY",null,1,"OK",cmd,r.conditionSha());
        assertThrows(PublicErrorException.class,()->service.submit(id,f.reviewer,UUID.randomUUID(),changedAmount));
        var more=f.apply(Action.TOP_UP,"1",null);
        assertThrows(PublicErrorException.class,()->f.approve(r));
        assertThrows(PublicErrorException.class,()->service.submit(id,f.reviewer,UUID.randomUUID(),approval));
        f.jdbc.update("UPDATE finance_v1.account SET creating=false WHERE scope=?",f.scope);
        assertThrows(PublicErrorException.class,()->f.approve(more));
        for(var x:List.of(more,r)) service.submit(id,f.reviewer,UUID.randomUUID(),f.review(x,false));
        assertEquals("0.000000",f.balance().incoming());
        assertEquals(State.REJECTED,service.get(id,f.reader,cmd).state());
        assertEquals(0,service.drain(10));
        assertThrows(PublicErrorException.class,()->service.get(id+1,f.reader,cmd));
        assertThrows(PublicErrorException.class,()->service.balance(id+1,f.reader));
    }

    @Test void lostSuccessRecoveredByOriginalReferenceEvenAfterStopAndMultipleWorkers() throws Exception {
        var r=f.apply(Action.TOP_UP,"1200.000001",null);
        f.approve(r);
        var key=r.commandId();
        assertEquals(State.UNKNOWN,service.dispatch(id,key,LOSE_ACK).state());
        assertEquals("0.000000",f.balance().available());
        f.jdbc.update("UPDATE finance_v1.account SET dispatching=false WHERE scope=?",f.scope);
        try(var pool=Executors.newFixedThreadPool(5)) {
            var attempts=new ArrayList<Future<Receipt>>();
            for(int i=0;i<7;i++) attempts.add(pool.submit(()->service.dispatch(id,key,DECLINE)));
            for(var t:attempts) assertEquals(State.POSTED,t.get(20,TimeUnit.SECONDS).state());
        }
        assertEquals("1200.000001",f.balance().available());
        assertEquals(1,service.entries(id,f.reader,null,5).items().size());
        assertEquals(1,f.jdbc.queryForObject("SELECT count(*) FROM isolated_channel_v1.result WHERE scope=?",Integer.class,f.scope));
        assertEquals(1,f.jdbc.queryForObject("SELECT count(*) FROM finance_v1.dispatch WHERE scope=? AND done",Integer.class,f.scope));
        assertTrue(service.get(id,f.maker,key).mine());
        assertFalse(service.get(id,f.reviewer,key).mine());
        assertThrows(DataAccessException.class,()->f.jdbc.update("DELETE FROM finance_v1.journal WHERE scope=?",f.scope));
        assertThrows(DataAccessException.class,()->f.jdbc.update("UPDATE finance_v1.movement SET posted=0 WHERE scope=?",f.scope));
    }

    @Test void lastRefundConcurrentLimitAndDefinitiveFailureReleaseOnlyOwnHold() throws Exception {
        var top=f.topUp("100").commandId().toString();
        String hold=UUID.randomUUID().toString();
        f.store.tx.executeWithoutResult(t->f.ledger.reserve(f.ledger.lock(id),hold,30000000,f.time.get()));
        assertThrows(PublicErrorException.class,()->f.apply(Action.REFUND,"100",top));
        var limited=f.apply(Action.REFUND,"70",top);
        assertEquals("0.000000",f.balance().available());
        f.approve(limited);
        assertEquals(State.DECLINED,service.dispatch(id,limited.commandId(),DECLINE).state());
        assertEquals("30.000000",f.balance().held());
        assertEquals("70.000000",f.balance().available());
        f.store.tx.executeWithoutResult(t->f.ledger.settle(f.ledger.lock(id),hold,30000000,false,digest("release"),f.time.get()));
        f.topUp("100");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            Callable<Receipt> full=()->{
                start.await();
                try {return f.apply(Action.REFUND,"100",top);}
                catch(PublicErrorException conflict) {return null;}
            };
            var one=pool.submit(full);
            var two=pool.submit(full);
            start.countDown();
            var accepted=Arrays.asList(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS));
            assertEquals(1,accepted.stream().filter(Objects::nonNull).count());
            assertThrows(PublicErrorException.class,()->f.apply(Action.REFUND,"0.000001",top));
            assertEquals("100.000000",f.balance().refunding());
            f.approve(accepted.stream().filter(Objects::nonNull).findFirst().orElseThrow());
            assertEquals(1,service.drain(10));
            assertEquals("100.000000",f.balance().available());
            assertEquals("0.000000",f.balance().refunding());
            assertThrows(PublicErrorException.class,()->f.apply(Action.REFUND,"50",top));
        }
    }

    @Test void journalAndMovementRollbackTogetherAndOldUnknownCanStillBeSettled() {
        var approval=f.apply(Action.TOP_UP,"7",null);
        f.approve(approval);
        var key=approval.commandId();
        f.jdbc.execute("ALTER TABLE finance_v1.movement ADD CONSTRAINT reject_post CHECK(ref<>'"+key+"' OR kind<>'TOP_UP') NOT VALID");
        try {
            assertThrows(DataAccessException.class,()->service.dispatch(id,key));
            assertTrue(service.entries(id,f.reader,null,5).items().isEmpty());
            assertEquals(State.UNKNOWN,service.get(id,f.reader,key).state());
            assertEquals("0.000000",f.balance().available());
            assertEquals("7.000000",f.balance().incoming());
        } finally {f.jdbc.execute("ALTER TABLE finance_v1.movement DROP CONSTRAINT reject_post");}
        int d=day(f.time.get());
        f.time.set(end(d));
        assertEquals("OPEN",service.closeDay(id,d).state());
        f.jdbc.update("UPDATE finance_v1.account SET creating=false,dispatching=false WHERE scope=?",f.scope);
        assertEquals(1,service.drain(10));
        assertEquals("CLOSED",service.closeDay(id,d).state());
        assertEquals("0.000000",service.closeDay(id,d).closing());
        f.time.set(end(d+1));
        assertEquals("7.000000",service.closeDay(id,d+1).closing());
        assertEquals(1,service.entries(id,f.reader,null,5).items().size());
        assertEquals(0,service.drain(10));
    }

    @Test void rollForwardSkipsUnmatchedAccountThenRevisitsIt() {
        var top=f.apply(Action.TOP_UP,"15",null);
        f.approve(top);
        assertEquals(State.POSTED,service.dispatch(id,top.commandId(),MISSING_REPORT).state());
        f.account(8);
        assertEquals(0,service.reconcile(0,1).cursor());
        f.time.set(end(day(f.time.get())));
        var open=service.reconcile(0,1);
        assertEquals(7,open.cursor());
        assertEquals(1,open.pending());
        var next=service.reconcile(open.cursor(),1);
        assertEquals(8,next.cursor());
        assertEquals(1,next.closed());
        assertEquals(0,service.reconcile(next.cursor(),1).cursor());
        assertNull(f.balance().closedThrough());
        f.channel.exportLine(id,top.commandId().toString());
        assertEquals(1,service.reconcile(0,5).closed());
        assertNotNull(f.balance().closedThrough());
        assertEquals(0,service.reconcile(0,5).closed());
    }

    @Test void lateReportBlocksDayAndLaterReversalLeavesOldPeriodImmutable() {
        int d=day(f.time.get());
        var top=f.apply(Action.TOP_UP,"15",null);
        f.approve(top);
        assertEquals(State.POSTED,service.dispatch(id,top.commandId(),MISSING_REPORT).state());
        String hold=UUID.randomUUID().toString();
        f.store.tx.executeWithoutResult(t->f.ledger.reserve(f.ledger.lock(id),hold,2000000,f.time.get()));
        f.store.tx.executeWithoutResult(t->f.ledger.settle(f.ledger.lock(id),hold,2000000,true,digest("impression"),f.time.get()));
        assertThrows(PublicErrorException.class,()->service.closeDay(id,d));
        f.time.set(end(d));
        Statement missing=service.closeDay(id,d);
        assertEquals("OPEN",missing.state());
        assertEquals(1,missing.unmatched());
        assertNull(f.balance().closedThrough());
        f.channel.exportLine(id,top.commandId().toString());
        Statement closed=service.closeDay(id,d);
        assertEquals("CLOSED",closed.state());
        assertEquals("13.000000",closed.closing());
        assertEquals("0.000000",closed.difference());
        assertThrows(DataAccessException.class,()->f.jdbc.update("UPDATE finance_v1.statement SET closing=13 WHERE scope=?",f.scope));
        assertThrows(PublicErrorException.class,()->f.apply(Action.REVERSE,"1","ad:"+hold));
        var credit=f.apply(Action.REVERSE,"2","ad:"+hold);
        f.approve(credit);
        assertEquals("15.000000",f.balance().posted());
        assertThrows(PublicErrorException.class,()->f.apply(Action.REVERSE,"2","ad:"+hold));
        assertEquals(closed,service.closeDay(id,d));
        f.time.set(end(d+1));
        var next=service.closeDay(id,d+1);
        assertEquals("13.000000",next.opening());
        assertEquals("15.000000",next.closing());
        var first=service.entries(id,f.reader,null,1);
        assertEquals("ad:"+hold,first.items().getFirst().originalRef());
        assertEquals(2,service.entries(id,f.reader,first.nextCursor(),10).items().size());
        assertEquals(2,service.statements(id,f.reader,null,5).items().size());
        assertEquals(2,service.commands(id,f.reviewer,null,5).items().size());
    }

    /** 账本恢复点早于渠道。关闭下发后只能找回已有回执，不能误发另一笔待办。 */
    @Test void restoreOlderLedgerWithNewerChannelWhileDispatchDisabled() throws Exception {
        var paid=f.apply(Action.TOP_UP,"12",null);
        f.approve(paid);
        var unsent=f.apply(Action.TOP_UP,"3",null);
        f.approve(unsent);
        try(var target=new PostgreSQLContainer<>("postgres:16-alpine")) {
            target.start();
            restoreSchema(target,"finance_v1");
            assertEquals(State.UNKNOWN,service.dispatch(id,paid.commandId(),LOSE_ACK).state());
            restoreSchema(target,"isolated_channel_v1");

            var recovered=new PilotFixture(target,f.scope);
            recovered.jdbc.update("UPDATE finance_v1.account SET creating=false,dispatching=false WHERE scope=?",f.scope);
            var worker=recovered.funds;
            assertEquals(State.QUEUED,worker.get(id,f.reader,paid.commandId()).state());
            assertEquals("15.000000",recovered.balance().incoming());
            assertEquals(1,worker.drain(10));
            assertEquals(State.POSTED,worker.get(id,f.reader,paid.commandId()).state());
            assertEquals(State.QUEUED,worker.get(id,f.reader,unsent.commandId()).state());
            recovered.time.addAndGet(65000);
            assertEquals(0,worker.drain(10));
            assertEquals("12.000000",recovered.balance().available());
            assertEquals("3.000000",recovered.balance().incoming());
            assertEquals(1,worker.entries(id,f.reader,null,10).items().size());
            assertEquals(1,recovered.jdbc.queryForObject(
                    "SELECT count(*) FROM isolated_channel_v1.result WHERE scope=?",Integer.class,f.scope));
            assertEquals(0,recovered.jdbc.queryForObject(
                    "SELECT attempts FROM finance_v1.dispatch WHERE scope=? AND advertiser_id=? AND command_id=?",
                    Integer.class,f.scope,id,unsent.commandId().toString()));
            assertEquals("0.000000",f.balance().available());

            // 排队未发仍阻止结账。次日恢复下发，按原号完成后分别复核两天的余额。
            int d=day(f.time.get());
            recovered.time.set(end(d));
            assertEquals("OPEN",worker.closeDay(id,d).state());
            recovered.jdbc.update("UPDATE finance_v1.account SET dispatching=true WHERE scope=?",f.scope);
            assertEquals(1,worker.drain(10));
            assertEquals(State.POSTED,worker.get(id,f.reader,unsent.commandId()).state());
            var first=worker.closeDay(id,d);
            assertEquals("CLOSED",first.state());
            assertEquals("12.000000",first.closing());
            recovered.time.set(end(d+1));
            var second=worker.closeDay(id,d+1);
            assertEquals("CLOSED",second.state());
            assertEquals(first.closing(),second.opening());
            assertEquals("15.000000",second.closing());
            assertEquals("0.000000",second.difference());
        }
    }

    /** 仅在两个临时容器中传递演练数据，按依赖顺序恢复账本和渠道。 */
    private static void restoreSchema(PostgreSQLContainer<?> target,String schema) throws Exception {
        String path="/tmp/"+schema+".dump";
        var dump=DB.execInContainer("pg_dump","-U",DB.getUsername(),"-Fc","-n",schema,"-f",path,DB.getDatabaseName());
        assertEquals(0,dump.getExitCode(),dump.getStderr());
        byte[] archive=DB.copyFileFromContainer(path,stream->stream.readAllBytes());
        target.copyFileToContainer(Transferable.of(archive),path);
        var restore=target.execInContainer("pg_restore","-U",target.getUsername(),"--exit-on-error",
                "-d",target.getDatabaseName(),path);
        assertEquals(0,restore.getExitCode(),restore.getStderr());
    }

    /** 45 越过 50 户分页边界，首户渠道缺行不能拖住最后一户，也不能跳过待结日。 */
    @Test void missingFirstAccountDoesNotStarvePageTwo() {
        var top=f.apply(Action.TOP_UP,"15",null);
        f.approve(top);
        assertEquals(State.POSTED,service.dispatch(id,top.commandId(),MISSING_REPORT).state());
        for(long offset=1;offset<=50;offset++) f.account(id+offset);
        int first=day(f.time.get());
        f.time.set(end(first));
        var page=service.reconcile(0,50);
        assertEquals(id+49,page.cursor());
        assertEquals(49,page.closed());
        assertEquals(1,page.pending());
        var last=service.reconcile(page.cursor(),50);
        assertEquals(1,last.closed());
        assertEquals(0,last.pending());
        assertEquals(0,last.cursor());
        assertEquals("CLOSED",service.closeDay(id+50,first).state());
        assertNull(f.balance().closedThrough());
        assertEquals(1,service.reconcile(0,50).pending());
        assertThrows(PublicErrorException.class,()->service.closeDay(id,first+1));
        f.channel.exportLine(id,top.commandId().toString());
        assertEquals(1,service.reconcile(0,50).closed());
        assertEquals("15.000000",service.closeDay(id,first).closing());
        assertEquals(0,service.reconcile(0,50).closed());
    }

    /** 资金按原资格结算，次日冲正不得改写已封存的前一日。 */
    @Test void fullRefundAndSpendScenarioClosesAtSeventyOneThenEighty() {
        int first=day(f.time.get());
        var top=f.topUp("100");
        String hold=UUID.randomUUID().toString();
        f.store.tx.executeWithoutResult(t->f.ledger.reserve(f.ledger.lock(id),hold,9000000,f.time.get()));
        assertEquals("91.000000",f.balance().available());
        assertEquals("9.000000",f.balance().held());
        f.store.tx.executeWithoutResult(t->f.ledger.settle(f.ledger.lock(id),hold,9000000,true,
                digest("batch2-visible"),f.time.get()));
        var refund=f.apply(Action.REFUND,"20",top.commandId().toString());
        f.approve(refund);
        var receipt=service.dispatch(id,refund.commandId());
        assertEquals(State.POSTED,receipt.state());
        assertEquals(receipt,service.dispatch(id,refund.commandId()));
        assertEquals("71.000000",f.balance().available());
        f.time.set(end(first));
        var closed=service.closeDay(id,first);
        assertEquals("CLOSED",closed.state());
        assertEquals("71.000000",closed.closing());
        assertEquals("0.000000",closed.difference());
        var reversal=f.apply(Action.REVERSE,"9","ad:"+hold);
        f.approve(reversal);
        assertThrows(PublicErrorException.class,()->f.apply(Action.REVERSE,"9","ad:"+hold));
        assertEquals("80.000000",f.balance().available());
        f.time.set(end(first+1));
        var next=service.closeDay(id,first+1);
        assertEquals("CLOSED",next.state());
        assertEquals(closed.closing(),next.opening());
        assertEquals("80.000000",next.closing());
        assertEquals("0.000000",next.difference());
        assertEquals(closed,service.closeDay(id,first));
    }
}
