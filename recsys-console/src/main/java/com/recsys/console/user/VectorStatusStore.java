package com.recsys.console.user;

import com.recsys.console.persistence.mapper.vectors.VectorStatusMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** 控制台固定到引擎的向量版本。连接凭据仅授权状态函数，禁止退回业务库。 */
@Component
@ConditionalOnProperty(name = "recsys.console.vectors.enabled", havingValue = "true")
final class VectorStatusStore implements AutoCloseable {
    private final String version;
    private final HikariDataSource pool;
    private final VectorStatusMapper mapper;

    VectorStatusStore(@Value("${VECTOR_STATUS_JDBC_URL}") String url,
                      @Value("${VECTOR_STATUS_USER}") String user,
                      @Value("${VECTOR_STATUS_PASSWORD_FILE}") Path secret,
                      @Value("${RECSYS_VECTORS_VERSION}") String version) throws Exception {
        if (!url.startsWith("jdbc:postgresql://") || user.isBlank() || !version.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("向量状态配置不完整");
        this.version = version;
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(Files.readString(secret).strip());
        config.setReadOnly(true);
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1500);
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "3");
        pool = new HikariDataSource(config);
        try {
            var factory = SpringSqlSessions.create(pool, "classpath*:mapper/console/vectors/*.xml");
            mapper = SpringSqlSessions.postgres(factory).getMapper(VectorStatusMapper.class);
        } catch (Exception failure) {
            pool.close();
            throw failure;
        }
    }

    /** 版本不可见时由用户 360 显示未知。 */
    boolean hasProfile(long user) {
        return Objects.requireNonNull(mapper.present(version, user), "向量版本不可用");
    }

    /** 宿主关闭时释放专用只读连接。 */
    @Override public void close() { pool.close(); }
}
