package com.recsys.console.observation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.diagnosis.DiagnosisService;
import com.recsys.console.persistence.config.ConsolePersistenceConfiguration;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.console.report.ReportService;
import com.recsys.console.system.SystemHealthProperties;
import com.recsys.console.system.SystemHealthService;
import com.recsys.console.system.SystemMetrics;
import com.recsys.console.system.SystemMetricsService;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.LinkedMultiValueMap;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 显式执行的分钟级演练。真实回环探测、诊断、事件与数据库，测试值班身份和授权边界独立于实际组织。 */
class Ops1IncidentProbe {
    private static final String KEY = "service:membership";
    private final ObservationSettings options = new ObservationSettings(false,false,true,true,false,true,
            null,List.of(KEY),Map.of(),Map.of());
    private final ObjectMapper json = new ObjectMapper();

    /** 不修改时钟或生产采集周期，保留真正的同分钟重试与跨分钟持续信号。 */
    private static void nextMinute() throws InterruptedException {
        // sleep 按经过时间等待，墙钟校正可能令醒来时仍是上一分钟。以真实墙钟再次确认。
        long target = (System.currentTimeMillis() / 60_000 + 1) * 60_000 + 500;
        long remaining;
        while ((remaining = target - System.currentTimeMillis()) > 0) {
            Thread.sleep(remaining);
        }
    }

    private static ResourceAccess duty(String name) {
        var access = mock(ResourceAccess.class);
        when(access.scope()).thenReturn("ops1");
        when(access.actor()).thenReturn(name);
        doCallRealMethod().when(access).require(anyString(),anyString(),anyString());
        for (var action : List.of("view","claim","transfer","resolve")) {
            when(access.allows("incident",KEY,action)).thenReturn(true);
        }
        return access;
    }

    private IncidentController.Receipt submit(IncidentController client, ObservationMapper.Row row,
                                             String action, String member, UUID command) throws Exception {
        var request = new MockHttpServletRequest();
        var data = json.createObjectNode().put("action",action).put("commandId",command.toString())
                .put("expectedVersion",row.version());
        if (member != null) data.put("assigneeId",member);
        request.setContent(json.writeValueAsBytes(data));
        return client.submit(row.incidentId(),request);
    }

    /** 两个真实事务同时抢同一版本。只有乐观并发冲突属于预期失败。 */
    private int race(IncidentController[] clients, ObservationMapper.Row row) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var claims = List.of(0,1).stream().map(i -> pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                var command = UUID.randomUUID();
                String state;
                try {
                    state = submit(clients[i],row,"CLAIM",null,command).state();
                    assertThat(state).isEqualTo("COMPLETED");
                } catch (PublicHttpException conflict) {
                    assertThat(conflict.errorCode()).isEqualTo(ErrorCode.CONFLICT);
                    state = "REJECTED";
                }
                assertThat(clients[i].lookup(row.incidentId(),command.toString(),new LinkedMultiValueMap<>())
                        .state()).isEqualTo(state);
                return state;
            })).toList();
            var states = List.of(claims.getFirst().get(15,TimeUnit.SECONDS), claims.getLast().get(15,TimeUnit.SECONDS));
            assertThat(states).containsExactlyInAnyOrder("COMPLETED","REJECTED");
            return states.indexOf("COMPLETED");
        }
    }

    @Test @Timeout(360)
    void twoDutyMembersAndDatabaseOutage() throws Exception {
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine");
             var ctx = new AnnotationConfigApplicationContext()) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var db = new JdbcTemplate(ds);
            db.execute(Files.readString(Path.of("src/main/resources/db/observation/V001__observation.sql")));
            db.execute("""
                INSERT INTO obs_duty VALUES ('ops1','service:membership','m0','user0','甲'),
                                            ('ops1','service:membership','m1','user1','乙')
                """);
            ctx.getBeanFactory().registerSingleton("dataSource",ds);
            ctx.register(ConsolePersistenceConfiguration.class);
            ctx.refresh();
            var mapper = ctx.getBean(ObservationMapper.class);
            var tx = new DataSourceTransactionManager(ds);
            // 只使用 ops1_incident 分配的回环地址，测试签名留在 Python 夹具。
            var marker = Path.of(System.getProperty("ops1.marker"));
            var port = Integer.parseInt(System.getProperty("ops1.port"));
            var props = new SystemHealthProperties();
            var target = new SystemHealthProperties.Target();
            target.setService("membership");
            target.setName("ops1");
            target.setUrl("http://127.0.0.1:"+port);
            props.setTargets(List.of(target));
            var health = new SystemHealthService(props);
            var metrics = mock(SystemMetricsService.class);
            when(metrics.metrics()).thenReturn(new SystemMetrics(false,"unavailable","",null,null,null,null,0));
            var diagnosis = new DiagnosisService(health,metrics,mock(ReportService.class));
            var people = new ResourceAccess[]{duty("user0"),duty("user1")};
            var clients = new IncidentController[2];
            for (int i=0;i<2;i++) {
                clients[i] = new IncidentController(mapper,options,people[i],mock(IncidentPages.class),json,tx);
            }
            var collector = new IncidentCollector(options,people[0],diagnosis,mapper,tx,new AuthProperties());
            assertThat(health.health().getFirst().status()).isEqualTo("UP");
            // 在短窗口结束前不开始，防止同槽重复验证跨到下一分钟。
            if (System.currentTimeMillis()%60_000 > 50_000) nextMinute();
            Files.createFile(marker);
            assertThat(health.health().getFirst().message()).contains("HTTP 5");
            collector.sample();
            collector.sample();
            var opened = mapper.active("ops1",KEY);
            assertThat(opened.state()).isEqualTo("OPEN");
            assertThat(db.queryForObject("SELECT count(*) FROM obs_signal",Integer.class)).isOne();
            nextMinute();
            collector.sample();
            var sustained = mapper.active("ops1",KEY);
            assertThat(sustained.incidentId()).isEqualTo(opened.incidentId());
            assertThat(sustained.lastSeenAt()).isGreaterThan(opened.lastSeenAt());
            int winner = race(clients,opened);
            var claimed = mapper.active("ops1",KEY);
            assertThat(claimed.state()).isEqualTo("ACKNOWLEDGED");
            assertThat(claimed.assignee()).isEqualTo("user"+winner);
            var transfer = UUID.randomUUID();
            var moved = submit(clients[winner],claimed,"TRANSFER","m"+(1-winner),transfer);
            assertThat(submit(clients[winner],claimed,"TRANSFER","m"+(1-winner),transfer)).isEqualTo(moved);
            var assigned = mapper.active("ops1",KEY);
            assertThat(assigned.assignee()).isEqualTo("user"+(1-winner));
            when(people[1-winner].allows("incident",KEY,"resolve")).thenReturn(false);
            assertThatThrownBy(() -> submit(clients[1-winner],assigned,"RESOLVE",null,UUID.randomUUID()))
                    .isInstanceOfSatisfying(PublicHttpException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
            when(people[1-winner].allows("incident",KEY,"resolve")).thenReturn(true);
            Files.delete(marker);
            nextMinute();
            collector.sample();
            assertThat(mapper.active("ops1",KEY)).isEqualTo(assigned);
            assertThat(health.health().getFirst().status()).isEqualTo("UP");
            submit(clients[1-winner],assigned,"RESOLVE",null,UUID.randomUUID());
            assertThat(mapper.active("ops1",KEY)).isNull();
            assertThat(mapper.incident("ops1",opened.incidentId()).state()).isEqualTo("RESOLVED");
            assertThat(mapper.timeline("ops1",opened.incidentId())).hasSize(4);
            when(people[winner].allows("incident",KEY,"view")).thenReturn(false);
            assertThatThrownBy(() -> clients[winner].lookup(opened.incidentId(),transfer.toString(),
                    new LinkedMultiValueMap<>())).isInstanceOfSatisfying(PublicHttpException.class,
                    e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
            nextMinute();
            Files.createFile(marker);
            collector.sample();
            Files.delete(marker);
            var reopened = mapper.active("ops1",KEY);
            assertThat(reopened).as("新分钟故障必须重新开单").isNotNull();
            assertThat(reopened.incidentId()).isNotEqualTo(opened.incidentId());
            nextMinute();
            collector.sample();
            assertThat(health.health().getFirst().status()).isEqualTo("UP");
            submit(clients[1-winner],reopened,"RESOLVE",null,UUID.randomUUID());
            assertThat(mapper.active("ops1",KEY)).isNull();
            var signals = db.queryForList("SELECT outcome FROM obs_signal ORDER BY slot",String.class);
            assertThat(signals).containsExactly("FAIL","FAIL","PASS","FAIL","PASS");
            var audit = db.queryForList("""
                SELECT operation||'/'||decision FROM obs_audit WHERE decision<>'ALLOW' ORDER BY id
                """,String.class);
            assertThat(audit).containsExactlyInAnyOrder("OPEN/COMPLETED","CLAIM/COMPLETED",
                    "CLAIM/REJECTED","TRANSFER/COMPLETED","RESOLVE/COMPLETED","OPEN/COMPLETED",
                    "RESOLVE/COMPLETED");
            var history = Map.of("key",KEY,
                    "signals",db.queryForList("SELECT slot, at_ms, outcome FROM obs_signal ORDER BY slot"),
                    "audit",db.queryForList("""
                        SELECT actor,operation,decision,resource,command_id,recorded_at FROM obs_audit ORDER BY id
                        """));
            Files.write(marker.resolveSibling("incident-history.json"),json.writeValueAsBytes(history),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        }
    }
}
