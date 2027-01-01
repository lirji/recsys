package com.recsys.ad;

import com.recsys.ad.persistence.mapper.addb.AdReadTimeoutMapper;
import com.recsys.ad.persistence.mapper.derived.DerivedReadTimeoutMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.concurrent.*;
import java.util.function.Function;

/** 专用 PostgreSQL 只读池。每次只允许一条业务读，先取得非阻塞许可，再用事务局部时限约束该查询。 */
final class AdReadPool implements AutoCloseable {
    // Hikari 最小有效等待为 250ms，预算再短则不允许尝试取连接。
    static final int ACQUIRE_MS=250;
    final HikariDataSource pool;
    final Semaphore permits;
    final SqlSessionTemplate sessions;
    final TransactionTemplate tx;
    final int sqlMs;
    final java.util.function.LongFunction<String> timeout;

    AdReadPool(DataSource source,String domain,int capacity,int sqlMs,MeterRegistry metrics) throws Exception {
        if(!(source instanceof HikariDataSource original) || original.getJdbcUrl()==null
                || !original.getJdbcUrl().startsWith("jdbc:postgresql:")) throw new IllegalStateException("候选只允许专用 PostgreSQL 读连接");
        this.sqlMs=sqlMs;
        permits=new Semaphore(capacity);
        pool=new HikariDataSource();
        try {
            pool.setJdbcUrl(original.getJdbcUrl());
            pool.setUsername(original.getUsername());
            pool.setPassword(original.getPassword());
            pool.setDataSourceProperties((java.util.Properties)original.getDataSourceProperties().clone());
            pool.setReadOnly(true);
            pool.setPoolName("ad-candidate-"+domain);
            pool.setMinimumIdle(0);
            pool.setMaximumPoolSize(capacity);
            pool.setConnectionTimeout(ACQUIRE_MS);
            pool.setValidationTimeout(ACQUIRE_MS);
            pool.setInitializationFailTimeout(-1);
            pool.setConnectionInitSql(original.getConnectionInitSql());
            tx=new TransactionTemplate(new JdbcTransactionManager(pool));
            tx.setReadOnly(true);
            sessions=SpringSqlSessions.postgres(SpringSqlSessions.create(pool,"classpath*:mapper/ad/"+domain+"/**/*.xml"));
            // 创建时即核对专用会话的 Mapper，避免运行时拼接语句标识或跨库读取。
            timeout=switch(domain) {
                case "addb" -> sessions.getMapper(AdReadTimeoutMapper.class)::timeout;
                case "derived" -> sessions.getMapper(DerivedReadTimeoutMapper.class)::timeout;
                default -> throw new IllegalArgumentException("未知的广告候选读库");
            };
            metrics.gauge("recsys.ad.read.active",java.util.List.of(io.micrometer.core.instrument.Tag.of("domain",domain)),
                    permits,p->capacity-p.availablePermits());
        } catch(Exception e) {
            pool.close();
            throw e;
        }
    }

    <M,R> R read(Class<M> mapper,Function<M,R> query) {
        var budget=AdDeadline.current();
        budget.check();
        if(budget.remainingNanos()<=TimeUnit.MILLISECONDS.toNanos(ACQUIRE_MS))
            throw new CompletionException(new TimeoutException("剩余时间不足以安全借用读连接"));
        if(!permits.tryAcquire()) throw new RejectedExecutionException("专用读池已满");
        try {
            return tx.execute(status->{
                long ms=TimeUnit.NANOSECONDS.toMillis(budget.remainingNanos(sqlMs));
                if(ms<1) throw new CompletionException(new TimeoutException());
                try {
                    // 网络断连也须有界，Hikari 归还时恢复 networkTimeout。SQL 设置只作用于当前事务。
                    sessions.getConnection().setNetworkTimeout(Runnable::run,(int)ms+50);
                } catch(java.sql.SQLException e) {throw new IllegalStateException("无法设置读连接时限",e);}
                timeout.apply(ms);
                return budget.call(()->query.apply(sessions.getMapper(mapper)));
            });
        } finally {
            permits.release();
        }
    }

    @Override public void close() {pool.close();}
}
