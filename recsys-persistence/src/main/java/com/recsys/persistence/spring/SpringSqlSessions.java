package com.recsys.persistence.spring;

import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.recsys.persistence.MybatisSettings;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.MyBatisExceptionTranslator;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import javax.sql.DataSource;
import java.util.Objects;

/** 只装配会话工厂，不创建连接池、不执行 SQL；事务资源始终来自宿主显式指定的数据源。 */
public final class SpringSqlSessions {

    private SpringSqlSessions() {
    }

    /**
     * 已知为 PostgreSQL 的池（含分片代理）直接使用其错误码表。默认懒加载会在首次 SQL 失败后
     * 再开连接查询数据库产品名，停库时可能重复等待两个完整的连接超时。
     */
    public static SqlSessionTemplate postgres(SqlSessionFactory factory) {
        var translator = new MyBatisExceptionTranslator(
                () -> new SQLErrorCodeSQLExceptionTranslator("PostgreSQL"), true);
        return new SqlSessionTemplate(factory, factory.getConfiguration().getDefaultExecutorType(), translator);
    }

    /** XML 按逻辑数据源隔离，防止 adDb 的 Mapper 被默认库工厂自动装载。 */
    public static SqlSessionFactory create(DataSource dataSource, String mapperPattern) throws Exception {
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(Objects.requireNonNull(dataSource));
        factory.setConfiguration(MybatisSettings.create());
        factory.setTransactionFactory(new SpringManagedTransactionFactory());
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources(mapperPattern));
        GlobalConfig global = new GlobalConfig();
        global.setBanner(false);
        factory.setGlobalConfig(global);
        return Objects.requireNonNull(factory.getObject());
    }
}
