package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/** 独立运行账数据源，不允许缺参数时落回线上业务库。 */
final class JobDatabase {
    final TransactionTemplate tx;
    final SqlSessionTemplate sql;

    JobDatabase(DataSource source) throws Exception {
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setTimeout(10);
        sql = SpringSqlSessions.postgres(SpringSqlSessions.create(source, "classpath*:mapper/offline/jobs/*.xml"));
    }

    static JobDatabase connect(String url, String user, String password) throws Exception {
        if (url == null || !url.startsWith("jdbc:postgresql://") || user == null || user.isBlank()
                || password == null || password.isBlank()) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        return new JobDatabase(new DriverManagerDataSource(url, user, password));
    }
}
