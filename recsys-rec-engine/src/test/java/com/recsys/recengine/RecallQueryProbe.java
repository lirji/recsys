package com.recsys.recengine;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.TransactionIsolationLevel;
import org.apache.ibatis.transaction.Transaction;
import org.mybatis.spring.transaction.SpringManagedTransaction;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentLinkedQueue;

/** 仅用于独占网关测试。保持原数据源与延迟取连接时机，请求结束后才输出，不记录 SQL 和入参。 */
@Intercepts(@Signature(type = Executor.class, method = "query",
        args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}))
final class RecallQueryProbe implements Interceptor {
    private final ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
    private volatile int page;

    private record Sample(int page, String query, long connectionUs, long otherUs, boolean success) {}

    /** 在首个请求前安装。只接受项目原本的 Spring 事务工厂，避免覆盖其他事务策略。 */
    void install(SqlSessionFactory factory) {
        var config = factory.getConfiguration();
        var env = config.getEnvironment();
        if (env.getTransactionFactory().getClass() != SpringManagedTransactionFactory.class) {
            throw new IllegalStateException("探针要求默认 Spring 事务工厂");
        }
        config.setEnvironment(new Environment(env.getId(), new SpringManagedTransactionFactory() {
            @Override public Transaction newTransaction(DataSource ds, TransactionIsolationLevel level, boolean autoCommit) {
                return new MeasuredTransaction(ds);
            }
        }, env.getDataSource()));
        config.addInterceptor(this);
    }

    /** 网关探针按页串行发请求，已开始的查询保留启动时页号。 */
    void nextPage() { page++; }

    /** 返回采集到的不同页数，便于校验探针确实执行。 */
    int report() {
        samples.forEach(s -> System.out.printf("RECALL_SQL page=%d query=%s connectionUs=%d otherUs=%d success=%s%n",
                s.page(), s.query(), s.connectionUs(), s.otherUs(), s.success()));
        return (int) samples.stream().map(Sample::page).distinct().count();
    }

    /** 剩余时长包含动态 SQL、驱动往返、数据库执行与结果映射，并非数据库服务端耗时。 */
    @Override public Object intercept(Invocation call) throws Throwable {
        String id = ((MappedStatement) call.getArgs()[0]).getId();
        int current = page;
        if (current == 0 || !(id.startsWith("com.recsys.recall.persistence.mapper.derived.PublishedRecallMapper.")
                || id.endsWith(".RecallInputMapper.latestPositiveEvents"))) return call.proceed();
        var tx = (MeasuredTransaction) ((Executor) call.getTarget()).getTransaction();
        long before = tx.nanos;
        long start = System.nanoTime();
        boolean success = false;
        try {
            Object result = call.proceed();
            success = true;
            return result;
        } finally {
            long elapsed = System.nanoTime() - start;
            long connection = tx.nanos - before;
            String method = id.substring(id.lastIndexOf('.') + 1);
            if ("nearest".equals(method) && call.getArgs()[1] instanceof java.util.Map<?, ?> params) {
                method += "." + params.get("kind");
            }
            samples.add(new Sample(current, method, connection / 1000, (elapsed - connection) / 1000, success));
        }
    }

    /** 事务对象只由当前 SqlSession 顺序使用，复用连接时只计本次调用。 */
    private static final class MeasuredTransaction extends SpringManagedTransaction {
        private long nanos;
        MeasuredTransaction(DataSource source) { super(source); }
        @Override public Connection getConnection() throws SQLException {
            long start = System.nanoTime();
            try { return super.getConnection(); }
            finally { nanos += System.nanoTime() - start; }
        }
    }
}
