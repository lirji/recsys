package com.recsys.console.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.feature.FeatureSchema;
import com.recsys.console.persistence.config.ConsolePersistenceConfiguration;
import com.recsys.console.persistence.mapper.primary.ModelRegistryMapper;
import com.recsys.console.registry.ModelRegistryController.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@Testcontainers(disabledWithoutDocker=true)
class ModelRegistryPostgresTest {
    @Container static PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:16-alpine");
    static JdbcTemplate db;
    static AnnotationConfigApplicationContext ctx;
    final ObjectMapper json=new ObjectMapper();
    final ResourceAccess access=mock(ResourceAccess.class);
    ModelRegistryController registry;
    MockMvc mvc;
    String actor="maker";

    @BeforeAll static void start() throws Exception {
        var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        db=new JdbcTemplate(ds);
        db.execute(Files.readString(Path.of("src/main/resources/db/registry/V001__registry.sql")));
        ctx=new AnnotationConfigApplicationContext();
        ctx.getBeanFactory().registerSingleton("dataSource",ds);
        ctx.register(ConsolePersistenceConfiguration.class);
        ctx.refresh();
    }

    @AfterAll static void stop() { if(ctx!=null) ctx.close(); }

    @BeforeEach void before() {
        db.execute("TRUNCATE ml_command,ml_version,ml_evidence");
        when(access.actor()).thenAnswer(x -> actor);
        when(access.scope()).thenReturn("lab");
        when(access.allows(anyString(),anyString(),anyString())).thenReturn(true);
        registry=new ModelRegistryController(ctx.getBean(ModelRegistryMapper.class),access,
                new DataSourceTransactionManager(db.getDataSource()),true);
        mvc=MockMvcBuilders.standaloneSetup(registry).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private void register(String kind,String v) throws Exception {
        boolean model=kind.equals("models");
        var schema=new FeatureSchema(FeatureSchema.BASIC.stream().map(k -> new FeatureSchema.Field(k,"item",
                "FLOAT",0,0.001,100,10,50,"db","v1","public",List.of())).toList());
        var hashes=new HashMap<String,String>();
        for(String k:model?List.of("sample","code","parameters","model","vocabulary","evaluation")
                :List.of("generation","calculation")) hashes.put(k,v.repeat(64));
        var m=new Manifest("owner",List.of("rank"),List.of("a","b"),schema,model?"rank":"",
                model?"1":"",model?registry.detail("features","rank","1").row().digest():"",hashes);
        db.update("INSERT INTO ml_version(scope,kind,resource,version,strategy,target,manifest) VALUES('lab',?,'rank',?,'dfm','host',?)",
                kind,v,json.writeValueAsString(m));
    }

    private Command prepare(String kind,String v,String action,String previous,boolean partial) throws Exception {
        var row=registry.detail(kind,"rank",v).row();
        var probes=(partial?List.of("a"):List.of("a","b")).stream()
                .map(member -> new Probe(member,row.digest(),true,true,true,true)).toList();
        var proof=new Proof(row.digest(),row.revision(),action,"ticket",previous,true,true,10,0,probes);
        db.update("""
            INSERT INTO ml_evidence VALUES('lab',?,'rank',?,?,now()+interval '1 hour',false)
            ON CONFLICT(scope,kind,resource,version) DO UPDATE SET proof=excluded.proof,revoked=false
            """,kind,v,json.writeValueAsString(proof));
        return new Command("rank",v,row.revision(),action,"dfm/host","ticket",registry.detail(kind,"rank",v).policyRef());
    }

    private int send(String kind,UUID id,Command c) throws Exception {
        return mvc.perform(put("/api/console/"+kind.substring(0,kind.length()-1)+"-commands/"+id)
                .contentType("application/json").content(json.writeValueAsBytes(c))).andReturn().getResponse().getStatus();
    }

    private void progress(String kind,String v,String previous,String... steps) throws Exception {
        for(String step:steps) {
            actor=step.equals("APPROVED")?"reviewer":"maker";
            var c=prepare(kind,v,step,previous,false);
            assertEquals(200,send(kind,UUID.randomUUID(),c),step);
        }
    }

    @Test void failClosedAndConcurrentReplay() throws Exception {
        register("features","1");
        assertEquals(1,registry.list("features","",null,null,null).rows().size());
        assertEquals(1,registry.list("features","",null,null,"1".repeat(64)).rows().size());
        assertTrue(registry.list("features","",null,null,"2".repeat(64)).rows().isEmpty());
        var id=UUID.randomUUID();
        var partial=prepare("features","1","BACKFILLED","",true);
        assertEquals(409,send("features",id,partial));
        var full=prepare("features","1","BACKFILLED","",false);
        assertEquals(409,send("features",id,partial));
        db.execute("UPDATE ml_evidence SET revoked=true");
        assertEquals(409,send("features",id,full));
        db.execute("UPDATE ml_evidence SET revoked=false");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->send("features",id,full));
            var b=pool.submit(()->send("features",UUID.randomUUID(),full));
            assertEquals(Set.of(200,409),Set.of(a.get(),b.get()));
        }
        UUID winner=db.queryForObject("SELECT command_id FROM ml_command",UUID.class);
        assertEquals(200,send("features",winner,full));
        assertEquals(1,registry.receipt("feature",winner).revision());
        progress("features","1","","COMPARED");
        assertEquals(409,send("features",UUID.randomUUID(),prepare("features","1","APPROVED","",false)));
        actor="other";
        assertThrows(com.recsys.platform.web.PublicHttpException.class,()->registry.receipt("feature",winner));
        db.execute("UPDATE ml_evidence SET expires_at=now()");
        assertEquals(409,send("features",UUID.randomUUID(),prepare("features","1","APPROVED","",false)));
    }

    @Test void verifiesFeatureEvidenceAndRollsBackOnlyToPreviousBundle() throws Exception {
        register("features","1");
        progress("features","1","","BACKFILLED","COMPARED","APPROVED","ACTIVE");
        register("models","1");
        progress("models","1","","VALIDATED","APPROVED","SHADOW","CANARY","ACTIVE");
        String original=registry.detail("models","rank","1").row().digest();
        register("models","2");
        progress("models","2",original,"VALIDATED","APPROVED","SHADOW","CANARY");
        db.execute("UPDATE ml_evidence SET revoked=true WHERE kind='features'");
        assertEquals(409,send("models",UUID.randomUUID(),prepare("models","2","ACTIVE",original,false)));
        db.execute("UPDATE ml_evidence SET revoked=false WHERE kind='features'");
        progress("models","2",original,"ACTIVE");
        String newer=registry.detail("models","rank","2").row().digest();
        assertEquals(409,send("models",UUID.randomUUID(),prepare("models","1","ROLLBACK",original,false)));
        progress("models","1",newer,"ROLLBACK");
        assertEquals("ACTIVE",registry.detail("models","rank","1").row().state());
        assertEquals("STANDBY",registry.detail("models","rank","2").row().state());
        assertEquals(15,db.queryForObject("SELECT count(*) FROM ml_command",Integer.class));
    }
}
