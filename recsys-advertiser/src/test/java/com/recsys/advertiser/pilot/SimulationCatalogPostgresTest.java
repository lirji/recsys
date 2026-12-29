package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.advertiser.catalog.CampaignService;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.platform.web.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实控制角色、独立模拟库和受控目录读端。检查授权、快照冻结、并发上限、同号与异号取消。 */
@Testcontainers
class SimulationCatalogPostgresTest {
    @Container static final PostgreSQLContainer<?> DB=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String PASS=UUID.randomUUID().toString(),ACTOR="a".repeat(64);
    static final String SCOPE="lab";
    static final ObjectMapper JSON=new ObjectMapper();
    static final UUID SOURCE=UUID.randomUUID();
    static JdbcTemplate db;
    static DriverManagerDataSource control;
    CampaignService campaigns;
    SimulationService service;
    Manifest meta;
    Scenario scenario;

    @BeforeAll static void setup() throws Exception {
        var base=Path.of("recsys-offline/src/main/resources/db/ad-simulation");
        if(!Files.isDirectory(base)) base=Path.of("..").resolve(base);
        db=new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()));
        db.execute(Files.readString(base.resolve("V001__isolated_runs.sql")));
        for(String role:List.of("sim_api","sim_batch","sim_stage"))
            db.execute("CREATE ROLE "+role+" LOGIN NOINHERIT PASSWORD '"+PASS+"'");
        db.update("INSERT INTO simulation_v1.access_policy VALUES(?,'local','sim_api','sim_batch','sim_stage',true,true,true)",SCOPE);
        db.execute(Files.readString(base.resolve("grants.sql")));
        control=new DriverManagerDataSource(DB.getJdbcUrl(),"sim_api",PASS);
    }

    @BeforeEach void seed() throws Exception {
        db.execute("TRUNCATE simulation_v1.command,simulation_v1.run,simulation_v1.source,simulation_v1.trajectory");
        db.update("UPDATE simulation_v1.access_policy SET accepting=true,reading=true");
        campaigns=mock(CampaignService.class);
        var book=new CampaignBook(SCOPE,SOURCE,7,4,UUID.randomUUID(),5,"100",true,
                List.of(new CampaignBook.Campaign(10,"计划",CampaignBook.Objective.TRAFFIC,1,253402300799000L,
                        "Asia/Shanghai","50",CampaignBook.State.ACTIVE,1)),
                List.of(new CampaignBook.Group(20,10,"组",null,CampaignBook.Charge.CPC,0,24,"10",CampaignBook.State.ACTIVE,2)),
                List.of(new CampaignBook.Binding(30,20,42,1,1)));
        when(campaigns.effective(7,4)).thenReturn(book);
        service=new SimulationService(SCOPE,campaigns,control);
        meta=new Manifest(UUID.randomUUID(),SCOPE,SOURCE,7,4,10,20,30,1,null,CampaignBook.Objective.TRAFFIC,
                ACTOR,ACTOR,ACTOR,ACTOR,SimulationSpec.AUCTION,Frame.CENSUS,100L,10000L,253402300799000L,1,100,10000,null);
        var bytes=JSON.writeValueAsBytes(meta);
        db.update("""
                INSERT INTO simulation_v1.source(scope,snapshot_id,advertiser_id,manifest,manifest_sha,payload_sha,
                                                expires_ms,approval,accepting,readable)
                VALUES(?,?,7,?,?,?,?, 'test',true,true)
                """,SCOPE,meta.id().toString(),bytes,CatalogEventCodec.digest(bytes),ACTOR,meta.expiresMs());
        scenario=options(4);
    }

    private Scenario options(long seed) {
        return new Scenario(meta.id(),4,10,20,30,meta.objective(),ACTOR,100,10000,"20","1",2,seed);
    }
    private Receipt start(UUID cmd) {
        return service.submit(7,ACTOR,cmd,new Command(Action.START,null,scenario));
    }

    @Test void concurrentDuplicateAndCancelOnClosedAdmission() throws Exception {
        var id=UUID.randomUUID();
        try(var pool=Executors.newFixedThreadPool(4)) {
            var jobs=new ArrayList<Future<Receipt>>();
            for(int i=0;i<6;i++) jobs.add(pool.submit(()->start(id)));
            for(var job:jobs) assertEquals(id,job.get(10,TimeUnit.SECONDS).runId());
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM simulation_v1.command",Integer.class));
        Run detail=service.get(7,id);
        assertEquals(State.QUEUED,detail.state());
        assertEquals(10000000,detail.input().policy().groupLimit());
        assertEquals(meta,detail.manifest());
        assertTrue(service.inputs(8,0,5).items().isEmpty());
        assertThrows(PublicHttpException.class,()->service.command(8,id));
        assertThrows(PublicHttpException.class,()->service.get(8,id));
        assertThrows(PublicHttpException.class,()->service.submit(7,ACTOR,id,new Command(Action.START,null,options(8))));
        assertThrows(PublicHttpException.class,()->service.submit(7,"b".repeat(64),id,new Command(Action.START,null,scenario)));
        db.update("UPDATE simulation_v1.access_policy SET accepting=false");
        assertTrue(service.inputs(7,0,5).items().isEmpty());
        assertThrows(PublicHttpException.class,()->start(UUID.randomUUID()));
        var cancel=new Command(Action.CANCEL,id,null);
        var key=UUID.randomUUID();
        assertEquals(State.CANCELLED,service.submit(7,ACTOR,key,cancel).state());
        assertEquals(State.CANCELLED,service.submit(7,ACTOR,key,cancel).state());
        assertEquals(State.CANCELLED,start(id).state());
        assertThrows(PublicHttpException.class,()->service.submit(7,ACTOR,UUID.randomUUID(),cancel));
        db.update("UPDATE simulation_v1.source SET expires_ms=1");
        assertTrue(service.get(7,id).expired());
        db.update("UPDATE simulation_v1.source SET readable=false");
        assertTrue(service.history(7,0,5).items().isEmpty());
        assertThrows(PublicHttpException.class,()->service.get(7,id));
    }

    @Test void effectiveBindingAndIndependentAccountLimitAreMandatory() {
        var other=new Scenario(meta.id(),4,10,20,31,meta.objective(),ACTOR,100,10000,"20","1",2,0);
        assertThrows(PublicErrorException.class,()->service.submit(7,ACTOR,UUID.randomUUID(),new Command(Action.START,null,other)));
        assertThrows(PublicHttpException.class,()->new SimulationService("other",campaigns,control));
        for(int i=0;i<4;i++) start(UUID.randomUUID());
        assertThrows(PublicHttpException.class,()->start(UUID.randomUUID()));
        var page=service.history(7,0,2);
        assertEquals(2,page.items().size());
        var next=service.history(7,page.nextCursor(),2);
        assertNull(next.nextCursor());
        assertTrue(Collections.disjoint(page.items(),next.items()));
        assertEquals(4,db.queryForObject("SELECT count(*) FROM simulation_v1.command",Integer.class));
        db.update("UPDATE simulation_v1.access_policy SET reading=false");
        assertThrows(PublicHttpException.class,()->service.history(7,0,2));
    }

    @Test void httpRequestsDoNotCarryRawOpportunitiesOrPickThePolicy() throws Exception {
        var acl=mock(PilotAccess.class);
        when(acl.require(7,"simulation_run",true)).thenReturn(ACTOR);
        var mvc=MockMvcBuilders.standaloneSetup(new SimulationController(service,acl))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var id=UUID.randomUUID();
        String root="/api/advertiser/7/",path=root+"simulation-commands/"+id;
        mvc.perform(get(root+"simulations/inputs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].version").value("4")).andExpect(jsonPath("$.items[0].rows").doesNotExist());
        String body=JSON.writeValueAsString(new Command(Action.START,null,scenario));
        mvc.perform(put(path).contentType("application/json").content(body.replace("{","{\"rows\":[],")))
                .andExpect(status().isBadRequest());
        mvc.perform(put(path).contentType("application/json").content(body)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.runId").value(id.toString()));
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("QUEUED"));
        mvc.perform(get(root+"simulations/"+id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.input.policy.groupLimit").value("10000000"))
                .andExpect(jsonPath("$.actorSha").doesNotExist());
        doThrow(PersonalRequests.denied()).when(acl).require(7,"simulation_view",false);
        mvc.perform(get(path)).andExpect(status().isForbidden());
    }
}
