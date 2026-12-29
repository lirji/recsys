package com.recsys.recengine.experiment;

import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper;
import com.recsys.persistence.spring.PrimaryMybatisConfiguration;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;

/** 实库核实竞争提交、旧号恢复、不可变快照与多实例交集。 */
@Testcontainers
class ExperimentVersionPostgresTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    private JdbcTemplate db;
    private ExperimentAuthority service;
    private ResourceAccess access;
    private String v1;

    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        db=new JdbcTemplate(ds);
        String schema="test_"+UUID.randomUUID().toString().replace("-","");
        db.execute("create schema "+schema);
        ds.setSchema(schema);
        db.execute(new ClassPathResource("db/experiment-version/V001__experiment_version.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        var mapper=new SqlSessionTemplate(new PrimaryMybatisConfiguration().sqlSessionFactory(ds))
                .getMapper(ExperimentVersionMapper.class);
        access=mock(ResourceAccess.class);
        when(access.scope()).thenReturn("demo");
        when(access.actor()).thenReturn("a");
        var base=new ExperimentProperties();
        var layer=new ExperimentProperties.Layer();
        layer.setVariants(List.of(new ExperimentProperties.Variant()));
        base.setLayers(Map.of("rank",layer));
        service=new ExperimentAuthority(mapper,access,base,
                new DefaultListableBeanFactory().getBeanProvider(StringRedisTemplate.class),ds,"n1",false,true);
        service.initialize(new VersionPayload(base,Map.of()));
        service.refresh();
        v1=service.loaded().version();
        db.update("update experiment_head set writable=true");
    }

    @AfterEach void cleanup(){ if(service!=null) service.close(); }

    private static byte[] command(String id,String version,String action) {
        return ("{\"commandId\":\""+id+"\",\"expectedVersion\":\""+version+"\","+action+"}").getBytes(StandardCharsets.UTF_8);
    }
    private static final String CLEAR="\"action\":\"CLEAR\"";

    @Test void replayAndRollback() {
        String id=UUID.randomUUID().toString();
        var c=command(id,v1,"\"action\":\"APPLY\",\"changes\":{\"enabled\":true,\"layers\":[]}");
        var before=service.version(v1);
        var r=service.submit(c);
        assertThat(service.current(true).get("version")).isEqualTo(r.version());
        assertThat(service.receipt(id)).isEqualTo(r);
        assertThat(service.submit(c)).isEqualTo(r);
        assertThatThrownBy(()->service.submit(command(id,v1,CLEAR))).isInstanceOf(PublicHttpException.class);
        var back=service.submit(command(UUID.randomUUID().toString(),r.version(),
                "\"action\":\"ROLLBACK\",\"targetVersion\":\""+v1+"\""));
        assertThat(back.version()).isNotEqualTo(v1);
        assertThat(service.version(v1)).isEqualTo(before);
        assertThat(service.version(back.version()).get("snapshot")).isEqualTo(before.get("snapshot"));
        when(access.actor()).thenReturn("b");
        assertThatThrownBy(()->service.receipt(id)).isInstanceOf(PublicHttpException.class);
        assertThat(db.queryForObject("select count(*) from experiment_version",Integer.class)).isEqualTo(3);
    }

    @Test void httpContract() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new ExperimentVersionController(service))
                .setControllerAdvice(new com.recsys.platform.web.GlobalExceptionHandler()).build();
        String path="/api/experiment/", id=UUID.randomUUID().toString();
        mvc.perform(get(path+"versions")).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(v1));
        mvc.perform(get(path+"versions/"+v1)).andExpect(status().isOk()).andExpect(jsonPath("$.snapshot.enabled").value(false));
        mvc.perform(post(path+"commands").contentType("application/json").content(command(id,v1,CLEAR)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.commandId").value(id));
        mvc.perform(get(path+"commands/"+id)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("COMPLETED"));
        mvc.perform(post(path+"commands").contentType("application/json").content(command(UUID.randomUUID().toString(),v1,CLEAR)))
                .andExpect(status().isConflict());
    }

    @Test void concurrency() throws Exception {
        var barrier=new CyclicBarrier(2);
        Callable<String> race=()->{
            var id=UUID.randomUUID().toString();
            barrier.await();
            try { service.submit(command(id,v1,CLEAR)); }
            catch(PublicHttpException conflict) { assertThat(conflict.getStatusCode().value()).isEqualTo(409); }
            return service.receipt(id).state();
        };
        try(var executor=Executors.newFixedThreadPool(2)) {
            var x=executor.submit(race);var y=executor.submit(race);
            assertThat(List.of(x.get(),y.get())).containsExactlyInAnyOrder("COMPLETED","REJECTED");
        }
        assertThat(db.queryForObject("select count(*) from experiment_version",Integer.class)).isEqualTo(2);
    }

    @Test void evidence() {
        db.update("insert into experiment_membership values('demo',gen_random_uuid(),array['a','b'],1,100,20)");
        for(String name:List.of("a","b")){
            var boot=UUID.randomUUID();
            for(int time:new int[]{10,20,30,60})
                db.update("insert into experiment_applied values('demo',?,?,?,?)",name,boot,v1,time+(name.equals("b")?2:0));
        }
        assertThat(db.queryForList("select from_ms,to_ms from experiment_effective_v1"))
                .containsExactly(Map.of("from_ms",12L,"to_ms",30L));
        db.update("insert into experiment_applied values('demo','unlisted',gen_random_uuid(),?,16)",v1);
        assertThat(db.queryForList("select * from experiment_effective_v1")).isEmpty();
    }

    @Test void stopWritesKeepsReceiptsAndFrozenVersions() {
        var c=command(UUID.randomUUID().toString(),v1,CLEAR);
        var receipt=service.submit(c);
        db.update("update experiment_head set writable=false");
        assertThat(service.submit(c)).isEqualTo(receipt);
        assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),receipt.version(),CLEAR)))
                .isInstanceOf(PublicHttpException.class);
        assertThat(service.loaded().version()).isEqualTo(v1);
        service.refresh();
        assertThat(service.loaded().version()).isEqualTo(receipt.version());
        assertThat(service.loadVersion(v1).version()).isEqualTo(v1);
    }

    @Test void invalidPayloadNoWrites() {
        for(var bad:List.of(CLEAR+",\"other\":true", CLEAR+",\"action\":\"CLEAR\"",
                "\"action\":\"APPLY\",\"changes\":{\"layers\":[{\"layer\":\"bad\",\"enabled\":true,\"weights\":[]}]}")) {
            assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),v1,bad))).isInstanceOf(PublicHttpException.class);
        }
        assertThat(db.queryForObject("select count(*) from experiment_command",Integer.class)).isZero();
    }
}
