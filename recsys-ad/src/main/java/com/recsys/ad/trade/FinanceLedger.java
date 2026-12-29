package com.recsys.ad.trade;

import com.recsys.ad.persistence.mapper.addb.FinanceMapper;
import com.recsys.ad.persistence.model.FinanceRows.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.*;

import static com.recsys.ad.trade.PilotStore.*;

/** 广告与财务共享的入账原语。只在调用方已锁定账户的短事务内改变金额。 */
final class FinanceLedger {
    private static final ZoneId SHANGHAI=ZoneId.of("Asia/Shanghai");
    private final PilotStore store;
    final FinanceMapper sql;

    FinanceLedger(PilotStore store) {
        this.store=store;
        sql=store.sessions.getMapper(FinanceMapper.class);
    }

    static int day(long ms) {return Math.toIntExact(Instant.ofEpochMilli(ms).atZone(SHANGHAI).toLocalDate().toEpochDay());}
    static long end(int day) {return LocalDate.ofEpochDay(day).plusDays(1).atStartOfDay(SHANGHAI).toInstant().toEpochMilli();}
    static String date(int day) {return LocalDate.ofEpochDay(day).toString();}
    static String money(long units) {return BigDecimal.valueOf(units,6).toPlainString();}

    /** API 的十进制不得有科学计数法、隐式四舍五入或负零。 */
    static long parse(String amount) {
        input(amount!=null && amount.matches("(?:0|[1-9][0-9]{0,9})(?:\\.[0-9]{1,6})?"));
        long value=new BigDecimal(amount).movePointRight(6).longValueExact();
        input(value>0 && value<=9_000_000_000_000_000L);
        return value;
    }

    Key keyOf(long id) {
        input(id>0);
        return new Key(store.scope,id);
    }

    Account lock(long id) {
        require(TransactionSynchronizationManager.hasResource(store.sessions.getConfiguration().getEnvironment().getDataSource()));
        var a=sql.lock(keyOf(id));
        require(a!=null);
        return a;
    }

    /** 账户、原预占归属与本地事件同事务。负值只能由带原号的释放和已核实的结算产生。 */
    void move(Account a,String ref,String kind,long posted,long held,long refunding,long incoming,long now) {
        var change=new Movement(a.scope(),a.advertiserId(),a.version()+1,ref,kind,posted,held,refunding,incoming,day(now),now);
        changed(sql.move(change));
        changed(sql.record(change));
    }

    /** 仅接收由签发时冻结的报价，签发和释放不产生日记账。 */
    void reserve(Account a,String id,long amount,long now) {
        match(a.delivering() && amount>0 && a.available()>=amount);
        move(a,"ad:"+id,"RESERVE",0,amount,0,0,now);
    }

    void settle(Account a,String id,long amount,boolean charge,String proof,long now) {
        match(amount>0 && amount<=a.held());
        if(charge) post(a,"ad:"+id,"CHARGE",amount,null,proof,now);
        else move(a,"ad:"+id,"RELEASE",0,-amount,0,0,now);
    }

    /** 一行凭证固化同币种借贷双方。冲正与退款在当前期另记，原凭证保持不变。 */
    void post(Account a,String id,String kind,long amount,String original,String proof,long now) {
        boolean up="TOP_UP".equals(kind),refund="REFUND".equals(kind),charge="CHARGE".equals(kind);
        boolean inflow=up || "REVERSE".equals(kind);
        input(amount>0 && (inflow || refund || charge) && hash(proof));
        var entry=new Posting(a.scope(),a.advertiserId(),id,kind,amount,inflow?(up?"CLEARING":"REVENUE"):"LIABILITY",
                inflow?"LIABILITY":(refund?"CLEARING":"REVENUE"),original,proof,day(now),now,a.version()+1);
        changed(sql.post(entry));
        move(a,id,kind,inflow?amount:-amount,charge?-amount:0,refund?-amount:0,inflow?-amount:0,now);
    }
}
