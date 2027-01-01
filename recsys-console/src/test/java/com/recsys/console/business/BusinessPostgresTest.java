package com.recsys.console.business;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.recsys.content.persistence.config.ContentPersistenceConfiguration;
import com.recsys.content.persistence.mapper.BusinessMapper;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;

import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.util.*;

/** 独占数据库验证冻结输入、真实 SQL、授权后的分页与中断恢复。 */
@Testcontainers(disabledWithoutDocker = true)
class BusinessPostgresTest {
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    static BusinessMapper db;
    static AnnotationConfigApplicationContext context;
    static TransactionTemplate tx;
    static ResourceAccess grants;
    static BusinessController controller;
    static BusinessQuery query;

    private static com.zaxxer.hikari.HikariDataSource source;

    @BeforeAll
    static void schema() {
        // 浏览器夹具与事务测试共用临时库，保留并发连接，避免每条查询重新握手。
        source = new com.zaxxer.hikari.HikariDataSource();
        source.setDataSource(
                new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        source.setMaximumPoolSize(4);
        source.setMinimumIdle(1);
        new ResourceDatabasePopulator(
                        new ClassPathResource("business-seed.sql"),
                        new ClassPathResource("db/business/V001__business.sql"),
                        new ClassPathResource("business-batches.sql"))
                .execute(source);
        context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("dataSource", source);
        context.register(ContentPersistenceConfiguration.class);
        context.refresh();
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db = context.getBean(BusinessMapper.class);
        grants = mock(ResourceAccess.class);
        when(grants.actor()).thenReturn("admin");
        when(grants.scope()).thenReturn("lab");
        when(grants.allows(anyString(), anyString(), anyString())).thenReturn(true);
        when(grants.allows("console_user", "23", "view")).thenReturn(false);
        query = new BusinessQuery(db, grants);
        controller = new BusinessController(query, db, grants, true);
    }

    @AfterAll
    static void close() {
        try {
            if (context != null) context.close();
        } finally {
            if (source != null) source.close();
        }
    }

    @Test
    void anotherDeploymentCannotReuseTheSamePrimaryKeys() {
        var other = mock(ResourceAccess.class);
        when(other.scope()).thenReturn("other");
        when(other.actor()).thenReturn("admin");
        when(other.allows(anyString(), anyString(), anyString())).thenReturn(true);
        var isolated = new BusinessQuery(db, other);
        for (String area : List.of("users", "items", "events", "audit")) {
            var forbidden =
                    assertThrows(
                            PublicHttpException.class,
                            () -> isolated.page(area, Map.of(), null, 20));
            assertEquals(403, forbidden.getStatusCode().value());
        }
    }

    @Test
    void catalogBeyondSampleWindow() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
            jdbc.update("INSERT INTO item(item_id,title,category) SELECT i,'Film%_'||i,'bulk' FROM generate_series(10001,16000) i");
            assertEquals(20, query.page("items", Map.of(), null, 20).items().size());
            var filters = Map.of("title", "film%_", "category", "bulk");
            var first = query.page("items", filters, null, 20);
            assertEquals(20, first.items().size());
            assertEquals("10021", query.page("items", filters, first.nextCursor(), 20)
                    .items().getFirst().get("id").asText());
            assertEquals(1, query.page("items", Map.of("id", "16000"), null, 20).items().size());
            assertThrows(PublicHttpException.class, () -> query.page("items", Map.of(), first.nextCursor(), 20));
            jdbc.update("UPDATE item SET title='changed' WHERE item_id=16000");
            assertThrows(PublicHttpException.class, () -> query.page("items", filters, first.nextCursor(), 20));
        });
    }

    @Test
    void frozen() {
        var p = query.page("events", Map.of("scene", "home"), null, 20);
        assertEquals(20, p.items().size());
        assertEquals("2", p.items().getFirst().get("id").asText());
        assertEquals(
                4,
                query.page("events", Map.of("scene", "home"), p.nextCursor(), 20).items().size());
        assertThrows(
                PublicHttpException.class,
                () -> query.page("events", Map.of(), p.nextCursor(), 20));
        assertTrue(
                controller
                        .overview(java.time.LocalDate.parse("2026-12-31"), "home", "")
                        .toString()
                        .contains("25.00% (1/4)"));
        assertEquals(20, query.page("users", Map.of(), null, 20).items().size());
        assertFalse(controller.item("101").isEmpty());
        assertFalse(controller.history("7").isEmpty());
        assertFalse(query.page("audit", Map.of(), null, 20).toString().contains("operator"));
    }

    private void send(UUID id, String action, String ref, String version, String digest) {
        var req = new MockHttpServletRequest("PUT", "/api/console/catalog/commands/" + id);
        req.setContentType("application/json");
        req.setContent(
                """
                {"action":"%s","resourceId":"%s","expectedVersion":"%s","digest":"%s"}
                """
                        .formatted(action, ref, version, digest)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        tx.executeWithoutResult(s -> controller.command(id, req));
    }

    @Test
    void resume() {
        var job = new CatalogImportJob(db);
        assertEquals(2, job.inspect("lab", "admin", "invalid").errors().size());
        String ref = "approved-01", digest = job.inspect("lab", "admin", ref).digest();
        UUID id = UUID.randomUUID();
        send(id, "RUN", ref, "0", digest);
        send(id, "RUN", ref, "0", digest);
        assertEquals("PAUSED", controller.receipt(id).get("state").asText());
        var stopped = new BusinessController(query, db, grants, false);
        assertEquals("PAUSED", stopped.receipt(id).get("state").asText());
        assertEquals(1, stopped.recent().size());
        assertThrows(
                PublicHttpException.class,
                () -> stopped.command(UUID.randomUUID(), new MockHttpServletRequest()));
        assertThrows(PublicHttpException.class, () -> send(id, "RESUME", ref, "1", digest));
        assertThrows(
                PublicHttpException.class,
                () -> send(UUID.randomUUID(), "RESUME", ref, "1", "changed"));
        assertEquals(1, new CatalogImportJob(db).inspect("lab", "admin", ref).position());
        send(UUID.randomUUID(), "RESUME", ref, "1", digest);
        assertEquals(2, job.inspect("lab", "admin", ref).position());
        assertTrue(db.allowed(List.of(501L, 502L)).isEmpty());
        send(UUID.randomUUID(), "PUBLISH", "501", "1", "");
        assertThrows(
                PublicHttpException.class,
                () -> send(UUID.randomUUID(), "WITHDRAW", "501", "1", ""));
        assertEquals(List.of(501L), db.allowed(List.of(501L)));
        send(UUID.randomUUID(), "WITHDRAW", "501", "2", "");
        assertTrue(db.allowed(List.of(501L)).isEmpty());
    }
}
