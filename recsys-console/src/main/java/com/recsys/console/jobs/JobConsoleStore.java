package com.recsys.console.jobs;

import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.jobs.ConsoleJobMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.web.PublicHttpException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 专用低权限账号，只能读取受限投影和投递意图。连接不注册为应用主数据源。 */
@Component
@ConditionalOnProperty(name="recsys.console.jobs.enabled",havingValue="true")
final class JobConsoleStore implements AutoCloseable {
    final ConsoleJobMapper mapper;
    final TransactionTemplate tx;
    private final HikariDataSource pool;

    @Autowired
    JobConsoleStore(@Value("${CONSOLE_JOBS_JDBC_URL}") String url,@Value("${CONSOLE_JOBS_DB_USER}") String user,
                    @Value("${CONSOLE_JOBS_DB_PASSWORD}") String password) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || password.isBlank()) {
            throw new IllegalArgumentException("任务查询需要单独配置只读投影和投递账号");
        }
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1800);
        config.setValidationTimeout(1000);
        config.addDataSourceProperty("connectTimeout","2");
        config.addDataSourceProperty("socketTimeout","5");
        pool=new HikariDataSource(config);
        try {
            var factory=SpringSqlSessions.create(pool,"classpath*:mapper/console/jobs/*.xml");
            mapper=SpringSqlSessions.postgres(factory).getMapper(ConsoleJobMapper.class);
            tx=new TransactionTemplate(new DataSourceTransactionManager(pool));
            tx.setTimeout(5);
        } catch (Exception failure) {
            pool.close();
            throw failure;
        }
    }

    void audit(String scope,String actor,String op,String resource) {
        if (mapper.audit(scope,actor,op,resource)!=1) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
    }

    /** 宿主关闭时排空本组件持有的小连接池。 */
    @Override public void close() { pool.close(); }
}
