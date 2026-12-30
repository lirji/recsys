package com.recsys.ad.trade;

import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static com.recsys.ad.trade.PilotStore.digest;
import static com.recsys.ad.trade.FinanceLedger.day;

/** 使用独立演练范围和实际 PostgreSQL 事务，每轮只推进本测试的业务时钟。 */
final class PilotFixture {
    final AtomicLong time=new AtomicLong(1798800000000L);
    final Operator maker=new Operator(digest("maker"),Role.MAKER);
    final Operator reviewer=new Operator(digest("reviewer"),Role.REVIEWER);
    final Operator reader=new Operator(digest("reader"),Role.READER);
    final JdbcTemplate jdbc;
    final PilotStore store;
    final FinanceCommandService funds;
    final IsolatedChannel channel;
    final FinanceLedger ledger;
    final String scope;
    final long advertiser=7;

    static void install(PostgreSQLContainer<?> db,String... extra) throws Exception {
        var jdbc=new JdbcTemplate(ds(db));
        jdbc.execute(script("finance/V001__journal.sql"));
        for(var file:extra) jdbc.execute(script(file));
    }

    private static String script(String file) throws Exception {
        return new ClassPathResource("db/"+file).getContentAsString(StandardCharsets.UTF_8);
    }

    private static DriverManagerDataSource ds(PostgreSQLContainer<?> db) {
        return new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword());
    }

    PilotFixture(PostgreSQLContainer<?> db) throws Exception {
        this(db,UUID.randomUUID().toString());
        account(advertiser);
    }

    /** 恢复时沿用原范围和库内账户，不重建期初或覆盖开关。 */
    PilotFixture(PostgreSQLContainer<?> db,String scope) throws Exception {
        this.scope=scope;
        var data=ds(db);
        jdbc=new JdbcTemplate(data);
        store=new PilotStore(new SqlSessionTemplate(SpringSqlSessions.create(data,"classpath*:mapper/ad/addb/**/*.xml")),data,scope);
        channel=new IsolatedChannel(store,time::get);
        ledger=new FinanceLedger(store);
        funds=new FinanceCommandService(store,channel,time::get);
    }

    void account(long id) {
        jdbc.update("""
                INSERT INTO finance_v1.account(scope,advertiser_id,currency,traffic,approval,first_day,creating,dispatching,delivering)
                VALUES(?,?,'CNY','ISOLATED','test',?,true,true,true)
                """,scope,id,day(time.get()));
    }

    Balance balance() {return funds.balance(advertiser,reader);}

    Request make(Action action,String amount,String orig) {
        return new Request(action,advertiser,amount,"CNY",orig,balance().version(),"LAB",null,null);
    }

    Receipt apply(Action action,String amount,String orig) {
        return funds.submit(advertiser,maker,UUID.randomUUID(),make(action,amount,orig));
    }

    Request review(Receipt receipt,boolean approve) {
        return new Request(approve?Action.APPROVE:Action.REJECT,advertiser,receipt.amount(),"CNY",receipt.originalRef(),
                balance().version(),"CHECK",receipt.commandId(),receipt.conditionSha());
    }

    void approve(Receipt r) {
        funds.submit(advertiser,reviewer,UUID.randomUUID(),review(r,true));
    }

    Receipt topUp(String amount) {
        var r=apply(Action.TOP_UP,amount,null);
        approve(r);
        return funds.dispatch(advertiser,r.commandId());
    }
}
