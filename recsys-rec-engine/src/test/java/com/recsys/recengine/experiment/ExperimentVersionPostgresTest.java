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
    private ExperimentVersionMapper mapper;

    private com.zaxxer.hikari.HikariDataSource ds;

    @BeforeEach void setup() throws Exception {
        var setupSource=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        db=new JdbcTemplate(setupSource);
        String schema="test_"+UUID.randomUUID().toString().replace("-","");
        db.execute("create schema "+schema);
        // 每个用例独占 schema。复用连接，让探针时效只考察真实请求间隔，仍用数据库时钟。
        ds=new com.zaxxer.hikari.HikariDataSource();
        ds.setDataSource(setupSource);
        ds.setSchema(schema);
        ds.setMaximumPoolSize(4);
        ds.setMinimumIdle(1);
        db=new JdbcTemplate(ds);
        db.execute(new ClassPathResource("db/experiment-version/V001__experiment_version.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        mapper=new SqlSessionTemplate(new PrimaryMybatisConfiguration().sqlSessionFactory(ds))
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

    @AfterEach void cleanup(){ try { if(service!=null) service.close(); } finally { if(ds!=null) ds.close(); } }

    private static byte[] command(String id,String version,String action) {
        return ("{\"commandId\":\""+id+"\",\"expectedVersion\":\""+version+"\","+action+"}").getBytes(StandardCharsets.UTF_8);
    }
    private static final String CLEAR="\"action\":\"CLEAR\"";

    @Test void missingAdmissionCannotActivateModel() {
        var model = new ExperimentProperties.Variant();
        model.setName("model");
        model.setWeight(50);
        model.setParams(Map.of("strategy", "onnx"));
        var base = service.loaded().payload().base;
        base.getLayers().get("rank").setVariants(List.of(new ExperimentProperties.Variant(),model));
        // 用真实的下一版本覆盖测试头，模拟迁移前已登记、但尚未打开的模型臂。
        var frozen = new VersionPayload(base, Map.of()).frozen();
        db.update("update experiment_version set payload=?,digest=?", frozen, VersionPayload.digest(frozen));
        var id=UUID.randomUUID().toString();
        assertThatThrownBy(()->service.submit(command(id,v1,
                "\"action\":\"APPLY\",\"changes\":{\"enabled\":true,\"layers\":[]}"))).isInstanceOf(PublicHttpException.class);
        assertThat(service.receipt(id).state()).isEqualTo("REJECTED");
    }

    @Test void requiresGuardForAnySecondaryArmAndBindsTheTarget() throws Exception {
        db.execute(new ClassPathResource("db/experiment-version/V003__guard.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        var base=service.loaded().payload().base;
        var next=new ExperimentProperties.Variant();
        next.setName("other");
        base.getLayers().get("rank").setVariants(List.of(new ExperimentProperties.Variant(),next));
        var initial=new VersionPayload(base,Map.of());
        db.update("update experiment_version set payload=?,digest=?", initial.frozen(), VersionPayload.digest(initial.frozen()));
        var change=command(UUID.randomUUID().toString(),v1,
                "\"action\":\"APPLY\",\"changes\":{\"enabled\":true,\"layers\":[]}");
        assertThatThrownBy(()->service.submit(change)).isInstanceOf(PublicHttpException.class);
        service.guards=true;
        db.update("insert into experiment_guard values ('demo',?,'wrong','lab',10,10,false,now()+interval '10 minutes')",v1);
        var apply="\"action\":\"APPLY\",\"changes\":{\"enabled\":true,\"layers\":[]}";
        assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),v1,apply)))
                .isInstanceOf(PublicHttpException.class);
        var approved=initial.change(VersionPayload.Intent.read(change));
        db.update("update experiment_guard set target_digest=?,expires_at=now()-interval '1 minute'",
                VersionPayload.digest(approved.frozen()));
        assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),v1,apply)))
                .isInstanceOf(PublicHttpException.class);
        db.update("update experiment_guard set expires_at=now()+interval '5 minutes'");
        assertThat(service.current(true)).containsKey("guard");
        var completed=service.submit(command(UUID.randomUUID().toString(),v1,apply));
        assertThat(completed.state()).isEqualTo("COMPLETED");
        var clear=service.submit(command(UUID.randomUUID().toString(),completed.version(),CLEAR));
        assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),clear.version(),
                "\"action\":\"ROLLBACK\",\"targetVersion\":\""+completed.version()+"\"")))
                .isInstanceOf(PublicHttpException.class);
    }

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
        var page=service.recent("test",null,null,null,1,null);
        assertThat(page.items()).hasSize(1);
        assertThat(page.nextCursor()).isNotBlank();
        assertThat(service.recent("test",null,null,null,1,page.nextCursor()).items().getFirst().commandId()).isEqualTo(id);
        when(access.actor()).thenReturn("b");
        assertThat(service.recent("test",null,null,null,1,null).items()).isEmpty();
        assertThatThrownBy(()->service.recent("test",null,null,null,1,page.nextCursor())).isInstanceOf(PublicHttpException.class);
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
        assertThat(service.recent("test","COMPLETED",null,null,20,null).items()).hasSize(1);
        assertThat(service.submit(c)).isEqualTo(receipt);
        assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),receipt.version(),CLEAR)))
                .isInstanceOf(PublicHttpException.class);
        assertThat(service.loaded().version()).isEqualTo(v1);
        service.refresh();
        assertThat(service.loaded().version()).isEqualTo(receipt.version());
        assertThat(service.loadVersion(v1).version()).isEqualTo(v1);
    }

    @Test void admissionRequiresOneFreshMatchingBootFromEveryMemberAndKeepsRollback() throws Exception {
        db.execute(new ClassPathResource("db/experiment-version/V002__rank_admission.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        db.update("insert into experiment_membership values('demo',gen_random_uuid(),array['n1','n2'],1,9999999999999,60000)");
        var gate = mock(RankAdmission.class);
        var proof = new ExperimentVersionMapper.RankProof("a".repeat(64), "b".repeat(64));
        when(gate.current()).thenReturn(proof);
        when(gate.required(any())).thenAnswer(inv -> ((VersionPayload) inv.getArgument(0)).snapshot.get("enabled"));
        when(gate.inspect("demo")).thenReturn(new RankAdmission.Observation(RankAdmission.State.READY, proof, 1));
        service.useAdmission(gate);
        service.refresh();
        String enable = "\"action\":\"APPLY\",\"changes\":{\"enabled\":true,\"layers\":[]}";
        var denied = command(UUID.randomUUID().toString(), v1, enable);
        assertThatThrownBy(() -> service.submit(denied)).isInstanceOf(PublicHttpException.class);
        assertThat(mapper.ready("demo", v1, proof)).isFalse();
        var missing = service.readiness(null);
        assertThat(missing.get("coverage")).isEqualTo(0.5);
        assertThat(missing.get("complete")).isEqualTo(false);
        assertThat(mapper.members("demo", (long) missing.get("asOf"))).extracting(ExperimentVersionMapper.Member::reason)
                .containsExactly("READY","MISSING");
        assertThatThrownBy(() -> service.readiness(Long.MAX_VALUE)).isInstanceOf(PublicHttpException.class);
        var boot = UUID.randomUUID().toString();
        mapper.observe("demo", "n2", boot, v1);
        mapper.recordProbe("demo", "n2", boot, v1, "READY",
                new ExperimentVersionMapper.RankProof(proof.probe(), "c".repeat(64)));
        assertThat(service.readiness(null).get("coverage")).isEqualTo(0.0);
        assertThat(mapper.ready("demo", v1, proof)).isFalse();
        mapper.recordProbe("demo", "n2", boot, v1, "READY", proof);
        assertThat(mapper.ready("demo", v1, proof)).isTrue();
        assertThat(service.readiness(null).get("complete")).isEqualTo(true);
        assertThat(service.readiness((long) missing.get("asOf")).get("coverage")).isEqualTo(0.5);
        // 批次允许 60 秒观测间距，但在线探针超过 15 秒即失效。不能继续晋级。
        db.update("update experiment_rank_probe set observed_ms=observed_ms-16000 where instance='n2'");
        assertThat(mapper.ready("demo", v1, proof)).isFalse();
        assertThat(mapper.members("demo", mapper.databaseTime())).extracting(ExperimentVersionMapper.Member::reason)
                .containsExactly("READY", "STALE");
        db.update("update experiment_rank_probe set observed_ms=observed_ms-90000 where instance='n2'");
        assertThat(mapper.ready("demo", v1, proof)).isFalse();
        mapper.recordProbe("demo", "n2", boot, v1, "READY", proof);
        for (String name : List.of("n2", "extra")) {
            String other = UUID.randomUUID().toString();
            mapper.observe("demo", name, other, v1);
            assertThat(service.readiness(null).get("complete")).isEqualTo(false);
            assertThat(mapper.ready("demo", v1, proof)).isFalse();
            db.update("update experiment_applied set at_ms=1 where boot=?::uuid", other);
        }
        // 已拒绝的命令不会因恢复后重投而改变含义，需显式发新命令。
        assertThatThrownBy(() -> service.submit(denied)).isInstanceOf(PublicHttpException.class);
        var active = service.submit(command(UUID.randomUUID().toString(), v1, enable));
        assertThat(mapper.rankProof("demo", active.version())).isEqualTo(proof);
        service.refresh();
        assertThat(service.loaded().version()).isEqualTo(active.version());
        when(gate.current()).thenReturn(null);
        var back = service.submit(command(UUID.randomUUID().toString(), active.version(),
                "\"action\":\"ROLLBACK\",\"targetVersion\":\"" + v1 + "\""));
        assertThat(mapper.rankProof("demo", back.version())).isNull();
        service.refresh();
        assertThat(service.loaded().version()).isEqualTo(back.version());
        doThrow(new PublicHttpException(com.recsys.common.error.ErrorCode.FORBIDDEN))
                .when(access).require("experiment","current","view");
        assertThatThrownBy(() -> service.readiness(null)).isInstanceOf(PublicHttpException.class);
    }

    @Test void admissionUsesActualVariantsIncludingDisabledLayerAndZeroWeights() {
        var properties = new ExperimentProperties();
        var layer = new ExperimentProperties.Layer();
        var first = new ExperimentProperties.Variant();
        first.setName("base"); first.setParams(Map.of("strategy","v1"));
        var next = new ExperimentProperties.Variant();
        next.setName("candidate"); next.setParams(Map.of("strategy","onnx"));
        layer.setVariants(List.of(first,next));
        properties.setLayers(Map.of("rank",layer));
        assertThat(new VersionPayload(properties, Map.of()).usesOnnx("onnx")).isFalse();
        assertThat(new VersionPayload(properties, Map.of("enabled",true)).usesOnnx("v1")).isTrue();
        assertThat(new VersionPayload(properties, Map.of("enabled",true, "rank.enabled",false)).usesOnnx("v1")).isFalse();
        assertThat(new VersionPayload(properties, Map.of("enabled",true, "rank.base.weight",0,
                "rank.candidate.weight",0)).usesOnnx("onnx")).isFalse();
    }

    @Test void invalidPayloadNoWrites() {
        for(var bad:List.of(CLEAR+",\"other\":true", CLEAR+",\"action\":\"CLEAR\"",
                "\"action\":\"APPLY\",\"changes\":{\"layers\":[{\"layer\":\"bad\",\"enabled\":true,\"weights\":[]}]}")) {
            assertThatThrownBy(()->service.submit(command(UUID.randomUUID().toString(),v1,bad))).isInstanceOf(PublicHttpException.class);
        }
        assertThat(db.queryForObject("select count(*) from experiment_command",Integer.class)).isZero();
    }
}
