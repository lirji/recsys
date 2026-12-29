package com.recsys.offline;

import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.simulation.SimulationWorkerMapper.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.recsys.offline.AdSimulationJob.*;
import static com.recsys.offline.SimulationReplayTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实 PostgreSQL、三个受限角色及独立安装者，验证轨迹不可换、并发领取、取消和迟交。 */
@Testcontainers
class AdSimulationPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String PASS=UUID.randomUUID().toString(),SCOPE="simulation";
    static JdbcTemplate db,control;
    static Worker publisher,runner;
    static DriverManagerDataSource ds(String user) {
        return new DriverManagerDataSource(DB.getJdbcUrl(),user,PASS);
    }
    static String script(String name) throws Exception {
        return new ClassPathResource("db/ad-simulation/"+name+".sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }
    @BeforeAll static void setup() throws Exception {
        db=new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()));
        db.execute(script("V001__isolated_runs"));
        for(String role:List.of("sim_api","sim_batch","sim_stage"))
            db.execute("CREATE ROLE "+role+" LOGIN NOINHERIT PASSWORD '"+PASS+"'");
        db.update("""
            INSERT INTO simulation_v1.access_policy VALUES(?,'isolated-test','sim_api','sim_batch','sim_stage',true,true,true)
            """,SCOPE);
        db.execute(script("grants"));
        control=new JdbcTemplate(ds("sim_api"));
        publisher=new Worker(ds("sim_stage"),SCOPE);
        runner=new Worker(ds("sim_batch"),SCOPE);
    }

    @BeforeEach void clean() {
        db.execute("TRUNCATE simulation_v1.run,simulation_v1.command,simulation_v1.source,simulation_v1.trajectory");
    }

    @Test void rolesDigestAndInitialQuarantineAreEnforced() throws Exception {
        var source=sample(Frame.CENSUS,5000,null);
        byte[] payload=JSON.writeValueAsBytes(source);
        var sha=CatalogEventCodec.digest(payload);
        var api=new Worker(ds("sim_api"),SCOPE);
        assertTrue(api.sql.permitted(SCOPE,"CONTROLLER"));
        assertFalse(api.sql.permitted("elsewhere","CONTROLLER"));
        assertFalse(runner.sql.permitted(SCOPE,"PUBLISHER"));
        assertFalse(new Worker(Objects.requireNonNull(db.getDataSource()),SCOPE).sql.permitted(SCOPE,"WORKER"));
        assertThrows(PublicErrorException.class,()->publisher.stage(payload,SHA));
        assertThrows(PublicErrorException.class,()->runner.stage(payload,sha));
        publisher.stage(payload,sha);
        publisher.stage(payload,sha);
        var modified=JSON.writeValueAsBytes(new Snapshot(source.manifest(),source.rows().subList(0,5)));
        assertThrows(PublicErrorException.class,()->publisher.stage(modified,CatalogEventCodec.digest(modified)));
        assertEquals(Boolean.FALSE,control.queryForObject("SELECT accepting OR readable FROM simulation_v1.source",Boolean.class));
        assertThrows(DataAccessException.class,()->control.queryForObject("SELECT payload FROM simulation_v1.trajectory",byte[].class));
        for(String user:List.of("sim_stage","sim_api","sim_batch"))
            assertThrows(DataAccessException.class,()->new JdbcTemplate(ds(user)).update("UPDATE simulation_v1.source SET readable=true"));
        db.execute("CREATE SCHEMA finance_v1");
        try {assertFalse(runner.sql.permitted(SCOPE,"WORKER"));}
        finally {db.execute("DROP SCHEMA finance_v1");}
    }

    private UUID queue() throws Exception {
        var source=sample(Frame.CENSUS,5000,null);
        byte[] payload=JSON.writeValueAsBytes(source);
        String sha=CatalogEventCodec.digest(payload);
        publisher.stage(payload,sha);
        db.update("UPDATE simulation_v1.source SET approval='test',accepting=true,readable=true WHERE snapshot_id=?",
                source.manifest().id().toString());
        var initial=frozen(source.manifest(),"100","5");
        var input=JSON.writeValueAsBytes(new Frozen(initial.scenario(),initial.policy(),sha));
        var run=UUID.randomUUID();
        control.update("""
          INSERT INTO simulation_v1.run(scope,advertiser_id,run_id,snapshot_id,payload_sha,frozen,frozen_sha)
          VALUES(?,7,?,?,?,?,?)
          """,SCOPE,run.toString(),source.manifest().id().toString(),sha,input,CatalogEventCodec.digest(input));
        return run;
    }

    @Test void oneLeaseOneResultAndOldAttemptsCannotOverwrite() throws Exception {
        queue();
        var won=new ArrayList<Claim>();
        try(var pool=Executors.newFixedThreadPool(3)) {
            var tasks=new ArrayList<Future<Claim>>();
            for(int i=0;i<3;i++) tasks.add(pool.submit(runner::claim));
            for(var result:tasks) {
                var claim=result.get(15,TimeUnit.SECONDS);
                if(claim!=null) won.add(claim);
            }
        }
        assertEquals(1,won.size());
        var first=won.getFirst();
        assertEquals(1,first.attempt());
        lapse();
        var latest=runner.claim();
        assertEquals(2,latest.attempt());
        assertEquals(0,runner.sql.finish(new Completion(first,"FAILED","STALE",null,null)));
        assertNull(runner.process(first));
        assertEquals(State.SUCCEEDED,runner.process(latest));
        assertNull(runner.claim());
        var bytes=control.queryForObject("SELECT result FROM simulation_v1.run",byte[].class);
        var report=JSON.readValue(bytes,Report.class);
        assertEquals(40,report.forecast().reach());
        assertEquals(880000,report.forecast().spendMicros());
        assertThrows(DataAccessException.class,()->control.update(
            "UPDATE simulation_v1.run SET state='CANCELLED',fence=fence+1"));
    }

    private static void lapse() {
        // 独立测试库将旧租约推进到过去，避免依赖真实休眠。触发器在所有业务操作前恢复。
        db.execute("""
              ALTER TABLE simulation_v1.run DISABLE TRIGGER simulation_transition;
              UPDATE simulation_v1.run SET lease_until=1 WHERE state='RUNNING';
              ALTER TABLE simulation_v1.run ENABLE TRIGGER simulation_transition
              """);
    }

    @Test void cancelledRevokedAndExhaustedNeverPublish() throws Exception {
        queue();
        var old=runner.claim();
        control.update("UPDATE simulation_v1.run SET state='CANCELLED',lease_until=NULL,fence=fence+1");
        assertNull(runner.process(old));
        queue();
        var invalid=runner.claim();
        db.update("UPDATE simulation_v1.source SET readable=false");
        assertNull(runner.process(invalid));
        assertNull(runner.claim());
        queue();
        for(int i=1;i<=3;i++) {
            assertEquals(i,runner.claim().attempt());
            lapse();
        }
        assertNull(runner.claim());
        queue();
        db.update("UPDATE simulation_v1.source SET expires_ms=1");
        assertNull(runner.claim());
        assertEquals(List.of("CANCELLED","REVOKED","FAILED","EXPIRED"),
                control.queryForList("SELECT state FROM simulation_v1.run WHERE result IS NULL ORDER BY seq",String.class));
    }
}
