package com.recsys.advertiser.pilot;

import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.platform.web.GlobalExceptionHandler;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static com.recsys.advertiser.pilot.SimulationCatalogPostgresTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 用指定离线最终 JAR 跨进程验证，运行方式见第 43 项。身份与目录固定，模拟轨迹完全合成。 */
@Testcontainers
class SimulationWorkerFlowIT {
    @Container static final PostgreSQLContainer<?> PG=DB;
    @TempDir Path dir;

    private void execute(String action,String user,Path artifact,String digest,String marker) throws Exception {
        var jar=Path.of(Objects.requireNonNull(System.getenv("SIMULATION_TEST_JAR"))).toRealPath();
        var log=dir.resolve(UUID.randomUUID()+".log");
        var command=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-XX:ActiveProcessorCount=2","-jar",jar.toString(),"--job=ad-simulation","--action="+action);
        command.directory(dir.toFile());
        var environment=command.environment();
        environment.keySet().removeIf(k->!Set.of("PATH","HOME","JAVA_HOME","TMPDIR","LANG","TZ").contains(k));
        environment.put("RECSYS_INTEGRATION_SCOPE",SCOPE);
        environment.put("RECSYS_SIMULATION_JDBC_URL",PG.getJdbcUrl());
        environment.put("RECSYS_SIMULATION_DB_USER",user);
        environment.put("RECSYS_SIMULATION_DB_PASSWORD",PASS);
        if(artifact!=null) {
            environment.put("RECSYS_SIMULATION_ARTIFACT",artifact.toRealPath().toString());
            environment.put("RECSYS_SIMULATION_SHA256",digest);
        }
        var process=command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60,TimeUnit.SECONDS));
            assertEquals(0,process.exitValue(),()->failureTypes(log));
            assertTrue(Files.readString(log).contains(marker));
        } finally {if(process.isAlive()) process.destroyForcibly();}
    }

    /** 失败只输出异常类型，绝不回传进程环境和连接串。 */
    private static String failureTypes(Path path) {
            try {
                return Files.readAllLines(path).stream().filter(s->s.contains("Caused by:"))
                        .map(x->x.substring(x.indexOf("Caused by:")+10).split(":",2)[0].trim())
                        .filter(x->x.matches("[A-Za-z0-9.$]+")).limit(4).toList().toString();
            } catch(Exception failure) {return "worker failed";}
    }

    @Test void frozenFileHttpAndStandaloneWorker() throws Exception {
        setup();
        // 隔离库禁止出现投放表。其余三类写探针同时核对表和序列，避免漏掉先写后删。
        String servingTables="SELECT count(*) FROM pg_class WHERE relname IN ('ad_servable','ad_event','ad_budget','ad_reservation')";
        assertEquals(0,db.queryForObject(servingTables,Integer.class));
        var probes=List.of("billing_ledger","user_behavior","experiment_assignment");
        for(String table:probes)db.execute("CREATE TABLE "+table+"(id bigserial primary key)");
        var f=new SimulationCatalogPostgresTest();
        f.seed();
        db.execute("TRUNCATE simulation_v1.command,simulation_v1.run,simulation_v1.source,simulation_v1.trajectory");
        long at=Instant.parse("2025-01-01T04:00:00Z").toEpochMilli();
        var m=new Manifest(UUID.randomUUID(),SCOPE,SOURCE,7,4,10,20,30,1,null,CampaignBook.Objective.TRAFFIC,
                ACTOR,ACTOR,ACTOR,ACTOR,SimulationSpec.AUCTION,Frame.CENSUS,at,at+60000,253402300799000L,1000,10000,5000,
                new Baseline("10","1",2,360,240,120,240,240,"2.640000"));
        var rows=new ArrayList<Opportunity>();
        for(int i=0;i<3;i++) for(long user=1;user<=120;user++)
            rows.add(new Opportunity(at+i*1000,user,(int)(user%4),null,true,4,0,1000000,1000000,
                    1000000,1000000,0,false));
        var original=JSON.writeValueAsBytes(new Snapshot(m,rows));
        var file=Files.write(dir.resolve("snapshot.json"),original);
        execute("IMPORT","sim_stage",file,CatalogEventCodec.digest(original),"simulation=STORED_PENDING_AUTHORIZATION");
        assertTrue(f.service.inputs(7,0,5).items().isEmpty());
        db.update("UPDATE simulation_v1.source SET approval='synthetic',readable=true,accepting=true");
        var acl=mock(PilotAccess.class);
        when(acl.require(7,"simulation_run",true)).thenReturn(ACTOR);
        var mvc=MockMvcBuilders.standaloneSetup(new SimulationController(f.service,acl))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String root="/api/advertiser/7/";
        var id=UUID.randomUUID();
        var scenario=new Scenario(m.id(),4,10,20,30,m.objective(),m.audience(),m.fromMs(),m.untilMs(),"10","1",2,47);
        mvc.perform(put(root+"simulation-commands/"+id).contentType("application/json")
                .content(JSON.writeValueAsBytes(new Command(Action.START,null,scenario)))).andExpect(status().isAccepted());
        execute("DRAIN","sim_batch",null,null,"simulation=SUCCEEDED");
        execute("DRAIN","sim_batch",null,null,"simulation=EMPTY");
        mvc.perform(get(root+"simulations/"+id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SUCCEEDED")).andExpect(jsonPath("$.result.sampledUnits").value(60))
                .andExpect(jsonPath("$.result.forecast.reach").value("120"))
                .andExpect(jsonPath("$.result.forecast.wins").value("240"))
                .andExpect(jsonPath("$.result.forecast.spendMicros").value("2640000"))
                .andExpect(jsonPath("$.result.comparison.spendErrorMicros").value("0"))
                .andExpect(jsonPath("$.result.intervals.repetitions").value(200));
        assertEquals(0,db.queryForObject(servingTables,Integer.class));
        for(String table:probes) {
            assertEquals(0,db.queryForObject("SELECT count(*) FROM "+table,Integer.class));
            assertFalse(db.queryForObject("SELECT is_called FROM "+table+"_id_seq",Boolean.class));
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM simulation_v1.run WHERE result IS NOT NULL",Integer.class));
        // 最后才放入同名空表，验证混库时拒绝继续服务，不修改权限函数。
        db.execute("CREATE TABLE ad_event(id bigint primary key)");
        var denied=assertThrows(com.recsys.platform.web.PublicHttpException.class,()->f.service.inputs(7,0,5));
        assertEquals(403,denied.getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM ad_event",Integer.class));
    }
}
