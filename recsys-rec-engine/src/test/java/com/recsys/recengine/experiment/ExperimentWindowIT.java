package com.recsys.recengine.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.recsys.common.constant.RedisKeys;
import com.recsys.persistence.spring.PrimaryMybatisConfiguration;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.RankProperties;
import com.recsys.rank.RuleRankService;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 20 隔离数据库和 Redis，两台独立 JVM 实际读取同一版本。进程控制只在父子管道上传递。 */
class ExperimentWindowIT {
    private static final String OWNER=System.getenv("BATCH2_OWNER");
    private static final String MODE=System.getenv("BATCH2_MODE");
    private static final String LABEL="recsys.batch2.rank";
    private static final String SCOPE="local48";
    private static final String PREFIX="WINDOW_RESULT ";
    private static final String KEY="rank.v1.weight";

    private static ExperimentProperties config() {
        var base=new ExperimentProperties();
        base.setEnabled(true);
        for(String name:List.of("recall","rank")) {
            var layer=new ExperimentProperties.Layer();
            layer.setSalt(name+"-local48");
            var variants=new ArrayList<ExperimentProperties.Variant>();
            for(String option:List.of("v1","placebo")) {
                var arm=new ExperimentProperties.Variant();
                arm.setName(option);
                arm.setWeight(40);
                if(name.equals("rank")) arm.setParams(Map.of("strategy","v1"));
                variants.add(arm);
            }
            layer.setVariants(variants);
            base.getLayers().put(name,layer);
        }
        return base;
    }

    private static List<String> tags(ExperimentService engine) {
        return java.util.stream.LongStream.rangeClosed(1,1000)
                .mapToObj(id->engine.assign(id,"feed").bucketTag()).toList();
    }

    /** 只读入口复用生产分桶。规则臂用固定物品特征，避免把同策略对照误报成 ONNX。 */
    public static void main(String[] args) throws Exception {
        var ds=new DriverManagerDataSource(System.getenv("URL"),System.getenv("LOGIN"),System.getenv("SECRET"));
        var mapper=new SqlSessionTemplate(new PrimaryMybatisConfiguration().sqlSessionFactory(ds))
                .getMapper(ExperimentVersionMapper.class);
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("CACHE_PORT")));
        factory.afterPropertiesSet();
        var redis=new StringRedisTemplate(factory);
        var beans=new DefaultListableBeanFactory();
        beans.registerSingleton("redis",redis);
        var provider=beans.getBeanProvider(StringRedisTemplate.class);
        var access=mock(ResourceAccess.class);
        when(access.scope()).thenReturn(SCOPE);
        when(access.actor()).thenReturn(args[0]);
        var base=config();
        var override=new ExperimentOverrideService(provider);
        var service=new ExperimentService(base,override);
        boolean initial=args[0].equals("seed");
        var authority=new ExperimentAuthority(mapper,access,base,provider,ds,args[0],initial,!MODE.equals("bootstrap"));
        try {
            if(initial) {
                redis.opsForHash().put(RedisKeys.EXP_OVERRIDE,KEY,"60");
                var before=tags(service);
                authority.start();
                reply(Map.of("tags",before,"version",authority.loaded().version(),"snapshot",authority.current(false)));
                return;
            }
            authority.start();
            ReflectionTestUtils.setField(service,"authority",authority);
            var admin=new ExperimentAdminController(provider,override,base);
            ReflectionTestUtils.setField(admin,"versions",authority);
            var denied=assertThrows(PublicHttpException.class,()->admin.setGlobalEnabled(false));
            reply(Map.of("pid",ProcessHandle.current().pid(),"legacy",denied.getStatusCode().value()));
            var input=new BufferedReader(new InputStreamReader(System.in));
            for(String op;(op=input.readLine())!=null;) {
                if(op.startsWith("{")) {
                    var id=VersionPayload.parse(op).required("commandId").asText();
                    int status=200;
                    try { authority.submit(op.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
                    catch(PublicHttpException ex) { status=ex.getStatusCode().value(); }
                    reply(Map.of("status",status,"receipt",authority.receipt(id)));
                    continue;
                }
                authority.refresh();
                var pinned=service.freeze(op.equals("now")?null:op);
                var sample=pinned.assign(1,"feed");
                assertEquals("v1",sample.rankStrategy());
                var scores=RuleRankService.scoreFrozen(List.of(1L,2L),Map.of(),
                        Map.of(2L,Map.of("item_pop_norm",1.0)),Map.of(),new RankProperties().getWeights());
                var at=mapper.databaseTime();
                var values=tags(pinned);
                authority.refresh();
                reply(Map.of("at",at,"instance",args[0],"tags",values,"version",pinned.pinnedVersion(),
                        "requested",sample.rankStrategy(),"served","rule","scores",scores.stream().map(i->i.score()).toList()));
            }
        } finally {
            authority.close();
            factory.destroy();
        }
    }

    private static void reply(Object value) {
        System.out.println(PREFIX+VersionPayload.encode(value));
        System.out.flush();
    }

    private static class Member implements AutoCloseable {
        final Process child;
        final BufferedReader reader;
        Member(String name, PostgreSQLContainer<?> pg, GenericContainer<?> cache) throws IOException {
            var pb=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                    "-D"+LABEL+"="+OWNER,"-Xmx384m","-XX:ActiveProcessorCount=2","-cp",
                    System.getProperty("surefire.test.class.path"),ExperimentWindowIT.class.getName(),name);
            pb.environment().clear();
            pb.environment().putAll(Map.of("URL",pg.getJdbcUrl(),"LOGIN",pg.getUsername(),"SECRET",pg.getPassword(),
                    "CACHE_PORT",cache.getMappedPort(6379).toString(),"BATCH2_MODE",MODE));
            child=pb.redirectErrorStream(true).start();
            reader=child.inputReader();
        }
        JsonNode receive() throws Exception {
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(65);
            while(System.nanoTime()<until) {
                if(reader.ready()||!child.isAlive()) {
                    var line=reader.readLine();
                    if(line==null) break;
                    if(line.startsWith(PREFIX)) return VersionPayload.parse(line.substring(PREFIX.length()));
                    System.out.println(line);
                } else Thread.sleep(10);
            }
            throw new IOException("版本进程退出或超时");
        }
        JsonNode call(String op) throws Exception {
            var writer=child.outputWriter();
            writer.write(op);
            writer.newLine();
            writer.flush();
            return receive();
        }
        @Override public void close() throws Exception {
            try {
                child.getOutputStream().close();
                assertTrue(child.waitFor(10,TimeUnit.SECONDS));
                assertEquals(0,child.exitValue());
            } finally {
                if(child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
    }

    @Test void experiment() throws Exception {
        var result=new LinkedHashMap<String,Object>();
        try(var pg=new PostgreSQLContainer<>("postgres:16-alpine").withLabel(LABEL,OWNER);
            var cache=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379).withLabel(LABEL,OWNER)) {
            pg.start();
            cache.start();
            var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var db=new JdbcTemplate(ds);
            db.execute(Files.readString(Path.of("src/main/resources/db/experiment-version/V001__experiment_version.sql")));
            db.execute(Files.readString(Path.of("../recsys-offline/src/main/resources/db/ab-report-context/V001__ab_report_context.sql")));
            try(var seed=new Member("seed",pg,cache)) { result.put("original",seed.receive()); }
            long start=clock(db);
            try(var a=new Member("a",pg,cache); var b=new Member("b",pg,cache)) {
                result.put("processes",List.of(a.receive(),b.receive()));
                db.update("insert into experiment_membership values (?,gen_random_uuid(),array['a','b'],?,?,15000)",
                        SCOPE,start,start+600000);
                var first=sample(a,b);
                result.put("initial",first);
                if(Set.of("publish","rollback").contains(MODE)) {
                    db.update("update experiment_head set writable=true");
                    try { publish(pg,db,a,b,result,first.getFirst().get("version").asText(),start); }
                    finally { db.update("update experiment_head set writable=false"); }
                }
                result.put("readOnly",db.queryForObject("select not writable from experiment_head",Boolean.class));
                result.put("start",start);
                result.put("anchors",db.queryForList("select instance,boot::text,version,at_ms from experiment_applied "
                        +"where at_ms>=? order by at_ms,instance",start));
                result.put("effective",db.queryForList("select version,from_ms,to_ms from experiment_effective_v1 order by from_ms"));
                result.put("versions",db.queryForList("select revision,version,parent,rollback_from,command_id::text,digest "
                        +"from experiment_version order by revision"));
            }
        }
        Files.writeString(Path.of(System.getenv("BATCH2_WINDOW")),VersionPayload.encode(result),StandardOpenOption.CREATE_NEW);
    }

    /** 两边首尾都留锚点，不把最后一次观察向未来外推。 */
    private static List<JsonNode> sample(Member a,Member b) throws Exception {
        a.call("now");
        b.call("now");
        var hits=List.of(a.call("now"),b.call("now"));
        a.call("now");
        return hits;
    }

    private static long clock(JdbcTemplate db) {
        return db.queryForObject("select floor(extract(epoch from clock_timestamp())*1000)::bigint",Long.class);
    }

    private static String apply(String version,int value) {
        var weights=List.of(Map.of("variant","v1","value",value));
        var layers=List.of(Map.of("layer","rank","weights",weights));
        return VersionPayload.encode(Map.of("commandId",UUID.randomUUID(),"expectedVersion",version,
                "action","APPLY","changes",Map.of("layers",layers)));
    }

    /** 管理员同时竞争原头，重放必须找回原号。回滚后旧交付仍绑定下发版本。 */
    private static void publish(PostgreSQLContainer<?> pg,JdbcTemplate db,Member a,Member b,
                                Map<String,Object> result,String version,long start) throws Exception {
        var x=apply(version,10);
        var y=apply(version,20);
        var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var one=pool.submit(()->{ barrier.await(5,TimeUnit.SECONDS); return a.call(x); });
            var two=pool.submit(()->{ barrier.await(5,TimeUnit.SECONDS); return b.call(y); });
            result.put("race",List.of(one.get(),two.get()));
        }
        result.put("replay",List.of(a.call(x),b.call(y)));
        var changed=sample(a,b);
        result.put("changed",changed);
        String current=changed.getFirst().get("version").asText();
        long end=clock(db);
        result.put("report",report(pg,db,start,end,changed));
        if(MODE.equals("rollback")) {
            result.put("back",a.call(VersionPayload.encode(Map.of("commandId",UUID.randomUUID(),"expectedVersion",current,
                    "action","ROLLBACK","targetVersion",version))));
            result.put("restored",sample(a,b));
            result.put("old",a.call(current));
            result.put("oldReplay",List.of(a.call(x),b.call(y)));
            result.put("reopened",readReport(db));
        }
    }

    private static Object readReport(JdbcTemplate db) {
        return db.queryForMap("select run_id::text,file_name,file_digest,from_ms,to_ms,rows_json::text as rows,"
                +"(select json_agg(json_build_object('version',version,'from_ms',from_ms,'to_ms',to_ms) order by ordinal)::text "
                +"from ab_report_segment) as segments from ab_report_run join eval_report on report_id=id");
    }

    private static String utc(long millis) {
        return Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDateTime().toString();
    }

    /** 同一主库生成、断开文件并从暂存记录恢复后再发布。 */
    private static Object report(PostgreSQLContainer<?> pg,JdbcTemplate db,long start,long end,List<JsonNode> hits)
            throws Exception {
        db.execute("create table user_behavior(user_id bigint,action text,bucket text,scene text,ts timestamp)");
        db.execute("comment on table user_behavior is '隔离命中统计输入'");
        for(var column:List.of("user_id","action","bucket","scene","ts"))
            db.execute("comment on column user_behavior."+column+" is '隔离统计字段'");
        for(var hit:hits) db.update("insert into user_behavior values(1,'IMPRESSION',?,'feed',?::timestamp)",
                hit.get("tags").get(0).asText(),utc(hit.get("at").longValue()));
        var work=Path.of(System.getenv("BATCH2_WINDOW")).getParent();
        for(String job:List.of("ab-report","publish-reports")) {
            var cmd=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                    "-XX:ActiveProcessorCount=2","-Xmx512m","-Duser.home="+work,"-D"+LABEL+"="+OWNER,"-jar",System.getenv("BATCH2_OFFLINE_JAR"),
                    "--job="+job,"--recsys.integration.scope="+SCOPE,"--recsys.offline.experiment-context.enabled=true",
                    "--recsys.offline.experiment-context.zone=UTC"));
            if(job.equals("ab-report")) cmd.addAll(List.of("--since="+utc(start),"--until="+utc(end)));
            var pb=new ProcessBuilder(cmd).directory(work.toFile()).redirectErrorStream(true)
                    .redirectOutput(work.resolve(job+".log").toFile());
            pb.environment().clear();
            // 报表宿主会扫描依赖 EmbeddingClient 的其他作业。只装配本地客户端，
            // 模型查找限定在本次空白用户目录，报表不做向量化，也不读取宿主凭据。
            // 两个未使用的分片入口也限定到本次容器，避免使用共享库默认地址。
            pb.environment().putAll(Map.of("PG_HOST",pg.getHost(),"PG_PORT",pg.getFirstMappedPort().toString(),
                    "PG_DB",pg.getDatabaseName(),"PG_USER",pg.getUsername(),"PG_PASSWORD",pg.getPassword(),
                    "PG_JDBC_URL",pg.getJdbcUrl(),"PG_DS1_JDBC_URL",pg.getJdbcUrl(),
                    "REDIS_PORT","1","EMBEDDING_PROVIDER","local"));
            var child=pb.start();
            try {
                assertTrue(child.waitFor(120,TimeUnit.SECONDS));
                assertEquals(0,child.exitValue(),job);
            } finally {
                if(child.isAlive()) child.destroyForcibly().waitFor();
            }
            var path=work.resolve("eval").resolve(db.queryForObject("select file_name from ab_report_run",String.class));
            assertEquals(db.queryForObject("select file_digest from ab_report_run",String.class),
                    VersionPayload.digest(Files.readString(path)));
            if(job.equals("ab-report")) Files.delete(path);
        }
        return readReport(db);
    }
}
