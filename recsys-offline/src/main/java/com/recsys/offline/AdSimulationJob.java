package com.recsys.offline;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.common.error.*;
import com.recsys.offline.persistence.mapper.simulation.SimulationWorkerMapper;
import com.recsys.offline.persistence.mapper.simulation.SimulationWorkerMapper.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

/** 仅启动独立模拟库最小上下文。导入者不可批准，执行者不接入投放、财务、行为、缓存或事件客户端。 */
public final class AdSimulationJob implements OfflineJob {
    static final String NAME="ad-simulation";
    static final ObjectMapper JSON=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    /** 固定作业名称，无任意 SQL 或文件参数。 */
    @Override public String name() { return NAME; }

    /** 调度端只能选择动作。导入路径与摘要由操作环境指定且禁止跟随符号链接。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        require(args.getNonOptionArgs().isEmpty() && args.getOptionNames().equals(Set.of("job","action"))
                && args.getOptionValues("action").size()==1);
        String action=args.getOptionValues("action").getFirst();
        if("IMPORT".equals(action)) {
            Path source=Path.of(env("ARTIFACT"));
            require(source.isAbsolute() && source.toRealPath().equals(source) && Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS));
            byte[] bytes;
            try(var stream=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS)) {bytes=stream.readNBytes(8388609);}
            database().stage(bytes,env("SHA256"));
            System.out.println("simulation=STORED_PENDING_AUTHORIZATION");
        } else {
            require("DRAIN".equals(action));
            System.out.println("simulation="+drain());
        }
    }

    static String drain() throws Exception {
        var db=database();
        var task=db.claim();
        if(task==null) return "EMPTY";
        var state=db.process(task);
        if(state==State.FAILED) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
        return state==null?"FENCED":state.name();
    }

    private static String env(String name) {
        String value=System.getenv("RECSYS_SIMULATION_"+name);
        require(value!=null && !value.isBlank());
        return value;
    }

    private static Worker database() throws Exception {
        String url=env("JDBC_URL");
        require(url.startsWith("jdbc:postgresql://"));
        return new Worker(new DriverManagerDataSource(url,env("DB_USER"),env("DB_PASSWORD")),
                System.getenv("RECSYS_INTEGRATION_SCOPE"));
    }

    private static void require(boolean ok) {
        if(!ok) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
    }

    /** 每次执行独立创建会话，领取、运算、提交之间不持有跨阶段事务。 */
    static final class Worker {
        final String scope;
        final SimulationWorkerMapper sql;
        final TransactionTemplate tx;

        Worker(DataSource ds,String scope) throws Exception {
            require(scope!=null && scope.matches("[A-Za-z0-9_-]{1,48}"));
            this.scope=scope;
            sql=SpringSqlSessions.postgres(SpringSqlSessions.create(ds,"classpath*:mapper/offline/simulation/**/*.xml"))
                    .getMapper(SimulationWorkerMapper.class);
            tx=new TransactionTemplate(new JdbcTransactionManager(ds));
            tx.setTimeout(5);
        }

        /** 按原始字节导入，重试只认同一摘要。新快照默认不可读且不可运行。 */
        void stage(byte[] bytes,String sha) throws Exception {
            require(sql.permitted(scope,"PUBLISHER") && bytes.length<=8388608 && CatalogEventCodec.digest(bytes).equals(sha));
            var snapshot=JSON.readValue(bytes,Snapshot.class);
            SimulationReplay.validate(snapshot);
            var m=snapshot.manifest();
            require(scope.equals(m.scope()));
            var summary=JSON.writeValueAsBytes(m);
            var source=new Source(scope,m.id().toString(),m.advertiserId(),summary,CatalogEventCodec.digest(summary),sha,m.expiresMs(),bytes);
            tx.executeWithoutResult(t->{
                if(sql.publish(source)==1) require(sql.store(source)==1);
                else require(sha.equals(sql.digest(scope,source.snapshotId())));
            });
        }

        /** 处理撤权、过期与超过三次失联的记录，单次只领取一个运行。 */
        Claim claim() {
            require(sql.permitted(scope,"WORKER"));
            sql.stale(scope);
            return sql.claim(scope);
        }

        /** 旧租约、取消或失权一律丢弃迟到结果。瞬时断库由下次接管，错误输入写稳定失败原因。 */
        State process(Claim task) {
            if(!scope.equals(task.scope()) || !sql.held(task)) return null;
            Completion completion;
            try {
                var trajectory=sql.payload(task);
                require(trajectory!=null);
                byte[] bytes=trajectory.payload();
                require(bytes!=null && task.payloadSha().equals(CatalogEventCodec.digest(bytes))
                        && task.frozenSha().equals(CatalogEventCodec.digest(task.frozen())));
                var snapshot=JSON.readValue(bytes,Snapshot.class);
                var input=JSON.readValue(task.frozen(),Frozen.class);
                require(task.payloadSha().equals(input.snapshotSha()) && scope.equals(snapshot.manifest().scope())
                        && task.snapshotId().equals(snapshot.manifest().id().toString())
                        && task.advertiserId()==snapshot.manifest().advertiserId());
                long[] next={0};
                var result=SimulationReplay.run(snapshot,input,()->{
                    long now=System.nanoTime();
                    if(next[0]!=0 && now-next[0]<0) return true;
                    next[0]=now+200_000_000L;
                    return sql.held(task);
                });
                var data=JSON.writeValueAsBytes(result);
                completion=new Completion(task,"SUCCEEDED",null,data,CatalogEventCodec.digest(data));
            } catch(CancellationException superseded) {
                return null;
            } catch(IllegalArgumentException | IOException | PublicErrorException invalid) {
                completion=new Completion(task,"FAILED","INPUT_INVALID",null,null);
            }
            return sql.finish(completion)==1?State.valueOf(completion.state()):null;
        }
    }
}
