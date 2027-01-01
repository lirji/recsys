package com.recsys.ad;

import com.recsys.ad.persistence.mapper.addb.AdCandidateMapper;
import com.recsys.common.ad.AdChannel;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 专用 PG 的真实锁等待。只在独占测试容器建最小副本，不改共享数据库或真实可售目录。 */
@Testcontainers
class AdReadPoolPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");

    private static AdDeadline budget() {return AdDeadline.remaining(TimeUnit.SECONDS.toNanos(3));}

    @Test void localTimeoutAndPermitAreReleasedWithoutChangingSharedDataSource() throws Exception {
        var admin=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        var db=new JdbcTemplate(admin);
        db.execute("""
            CREATE TABLE ad_servable (ad_id bigint,item_id bigint,advertiser_id bigint,quality_score double precision,
                max_bid double precision,servable boolean,bidwords_json text)
            """);
        db.update("INSERT INTO ad_servable VALUES(1,2,3,1,4,true,?)","[{\"id\":5,\"keyword\":\"phone\",\"bid\":4}]");
        var config=new AdProperties.Lanes();
        config.setConnections(2);
        config.setSqlMs(120);
        try(var primary=new HikariDataSource()) {
            primary.setJdbcUrl(PG.getJdbcUrl());
            primary.setUsername(PG.getUsername());
            primary.setPassword(PG.getPassword());
            try(var reads=new AdCandidateReads(primary,primary,config,new SimpleMeterRegistry())) {
                var owner=reads.ads;
                var pool=new JdbcTemplate(owner.pool);
                var identity=pool.queryForMap("SELECT pg_backend_pid() AS pid,current_setting('statement_timeout') AS limit_ms");
                assertTrue(owner.pool.isReadOnly());
                assertEquals(1,budget().call(()->reads.hot(5)).size());
                var hits=budget().call(()->reads.words(Set.of("phone"),Set.of("phone"),5));
                assertEquals(AdChannel.KW_EXACT,hits.getFirst().channel());
                assertEquals(5,hits.getFirst().bidwordId());

                try(var lock=admin.getConnection();var st=lock.createStatement()) {
                    lock.setAutoCommit(false);
                    st.execute("LOCK TABLE ad_servable IN ACCESS EXCLUSIVE MODE");
                    var error=assertThrows(RuntimeException.class,()->budget().call(()->reads.hot(5)));
                    Throwable root=error;
                    while(root.getCause()!=null) root=root.getCause();
                    assertInstanceOf(SQLException.class,root);
                    assertEquals("57014",((SQLException)root).getSQLState());
                    lock.rollback();
                }
                assertEquals(identity,pool.queryForMap("SELECT pg_backend_pid() AS pid,current_setting('statement_timeout') AS limit_ms"));
                var entered=new CountDownLatch(1);
                var release=new CountDownLatch(1);
                try(var worker=Executors.newSingleThreadExecutor()) {
                    var task=worker.submit(()->budget().call(()->owner.read(AdCandidateMapper.class,mapper->{
                        entered.countDown();
                        try {return release.await(4,TimeUnit.SECONDS);}
                        catch(InterruptedException interrupted) {throw new AssertionError(interrupted);}
                    })));
                    try {
                        assertTrue(entered.await(2,TimeUnit.SECONDS));
                        assertThrows(RejectedExecutionException.class,()->budget().call(()->reads.hot(5)));
                    } finally {release.countDown();}
                    assertTrue(task.get(2,TimeUnit.SECONDS));
                }
                assertEquals(1,budget().call(()->reads.hot(5)).size());
                assertEquals(1,owner.permits.availablePermits());
                assertEquals(0,owner.pool.getHikariPoolMXBean().getActiveConnections());
                assertFalse(primary.isReadOnly());
                assertNull(primary.getHikariPoolMXBean());
            }
        }
    }
}
