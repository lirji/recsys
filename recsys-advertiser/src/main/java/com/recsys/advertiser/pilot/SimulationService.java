package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.*;
import com.recsys.advertiser.catalog.CampaignService;
import com.recsys.advertiser.persistence.mapper.simulation.SimulationMapper;
import com.recsys.advertiser.persistence.mapper.simulation.SimulationMapper.*;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.SimulationSpec;
import com.recsys.common.ad.pilot.SimulationSpec.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.io.IOException;
import java.util.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 模拟元数据与运行受理。仅在首次启动时核对 C17 最新生效版本，重试按原号复用审计。 */
public final class SimulationService {
    private static final ObjectMapper JSON=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
    private final String scope;
    private final CampaignService campaigns;
    private final SimulationMapper sql;
    private final TransactionTemplate tx;

    /** 使用隔离数据库的控制角色，未核准或拥有原始轨迹读权限均拒绝启用。 */
    public SimulationService(String scope,CampaignService campaigns,DataSource db) throws Exception {
        this.scope=scope;
        this.campaigns=campaigns;
        sql=SpringSqlSessions.postgres(SpringSqlSessions.create(db,"classpath*:mapper/advertiser/simulation/**/*.xml"))
                .getMapper(SimulationMapper.class);
        tx=new TransactionTemplate(new JdbcTransactionManager(db));
        tx.setTimeout(5);
        check();
    }

    private void check() {if(!sql.permitted(scope)) throw denied();}
    private Owner key(long advertiser) {input(advertiser>0);check();return new Owner(scope,advertiser);}
    private static void changed(int n) {if(n!=1) throw conflict();}
    private static String sha(byte[] bytes) {return CatalogEventCodec.digest(bytes);}
    private static byte[] bytes(Object value) {
        try {return JSON.writeValueAsBytes(value);}
        catch(IOException invalid) {throw badRequest();}
    }
    private static <T> T decode(byte[] bytes,String digest,Class<T> type) {
        if(bytes==null || !sha(bytes).equals(digest)) throw unavailable();
        try {return JSON.readValue(bytes,type);}
        catch(IOException invalid) {throw unavailable();}
    }

    private Manifest manifest(Owner owner,String id,byte[] bytes,String digest) {
        var m=decode(bytes,digest,Manifest.class);
        SimulationSpec.verify(m);
        if(!scope.equals(m.scope()) || m.advertiserId()!=owner.advertiserId() || !m.id().toString().equals(id))
            throw unavailable();
        return m;
    }
    private Manifest source(Owner account,Source row) {
        var m=manifest(account,row.snapshotId(),row.manifest(),row.manifestSha());
        if(m.expiresMs()!=row.expiresMs()) throw unavailable();
        return m;
    }

    /** 仅返回获准、未过期且允许新任务的版本摘要。 */
    public Page<Manifest> inputs(long advertiser,long cursor,int limit) {
        var k=key(advertiser);
        var rows=sql.sources(k,null,before(cursor,limit),limit+1);
        return new Page<>(rows.stream().limit(limit).map(s->source(k,s)).toList(),
                rows.size()>limit?rows.get(limit-1).seq():null);
    }

    private long before(long cursor,int limit) {
        input(cursor>=0 && limit>=1 && limit<=20);
        return cursor==0?Long.MAX_VALUE:cursor;
    }

    /** 同一广告主串行受理，独立执行者仍需租约。禁止同号替换输入、主体或运行。 */
    public Receipt submit(long advertiser,String actor,UUID id,Command command) {
        var k=key(advertiser);
        input(id!=null && command!=null && command.action()!=null && actor!=null && actor.matches("[a-f0-9]{64}"));
        boolean start=command.action()==Action.START;
        input(start?command.runId()==null && command.scenario()!=null && command.scenario().snapshotId()!=null
                :command.runId()!=null && !command.runId().equals(id) && command.scenario()==null);
        String cmd=id.toString(),run=start?cmd:command.runId().toString();
        var audit=new Audit(k,actor,cmd,sha(bytes(List.of(k,actor,id,command))),command.action().name(),run);
        var prior=sql.command(k,cmd);
        if(prior!=null) return previous(prior,audit);
        // 在本地事务外读取已生效的全量版本。模拟冻结版本，启动不写任何目录或投放记录。
        var initial=start?prepare(k,cmd,command.scenario()):null;
        return tx.execute(t->{
            sql.lock(k);
            check();
            var duplicate=sql.command(k,cmd);
            if(duplicate!=null) return previous(duplicate,audit);
            if(start) changed(sql.enqueue(initial));
            else changed(sql.cancel(k,run));
            changed(sql.audit(audit));
            return receipt(sql.command(k,cmd));
        });
    }

    private Start prepare(Owner k,String id,Scenario scenario) {
        var found=sql.sources(k,scenario.snapshotId().toString(),Long.MAX_VALUE,1);
        if(found.isEmpty()) throw missing();
        var item=found.getFirst();
        var m=source(k,item);
        SimulationSpec.verify(m,scenario);
        var book=campaigns.effective(k.advertiserId(),scenario.version());
        var pinned=bytes(new Frozen(scenario,SimulationSpec.policy(m,book),item.payloadSha()));
        return new Start(k,id,item.snapshotId(),item.payloadSha(),pinned,sha(pinned));
    }

    private static Receipt previous(Recorded row,Audit a) {
        if(!a.actorSha().equals(row.actorSha())) throw denied();
        if(!a.intent().equals(row.intent())) throw conflict();
        return receipt(row);
    }
    private static Receipt receipt(Recorded row) {
        if(row==null) throw missing();
        return new Receipt(UUID.fromString(row.commandId()),Action.valueOf(row.action()),UUID.fromString(row.runId()),
                State.valueOf(row.state()));
    }

    /** 按原号查询当前状态，无提交或续租副作用。 */
    public Receipt command(long advertiser,UUID id) {
        return receipt(sql.command(key(advertiser),id.toString()));
    }

    private Run view(Owner k,Task row) {
        var input=decode(row.frozen(),row.frozenSha(),Frozen.class);
        var manifest=manifest(k,row.snapshotId(),row.manifest(),row.manifestSha());
        SimulationSpec.verify(manifest,input.scenario());
        var result=row.result()==null?null:decode(row.result(),row.resultSha(),Report.class);
        if(!input.snapshotSha().equals(row.payloadSha()) || (result!=null && !input.snapshotSha().equals(result.snapshotSha())))
            throw unavailable();
        return new Run(UUID.fromString(row.runId()),State.valueOf(row.state()),row.expired(),row.attempt(),
                row.createdMs(),row.updatedMs(),row.reason(),manifest,input,result);
    }

    /** 历史结果保留原版本，估计过期单独标记。撤销读取授权后隐藏详情。 */
    public Run get(long advertiser,UUID id) {
        var k=key(advertiser);
        var found=sql.runs(k,id.toString(),Long.MAX_VALUE,1);
        if(found.isEmpty()) throw missing();
        return view(k,found.getFirst());
    }

    /** 限制页大小，翻页不会加载单条轨迹。 */
    public Page<Run> history(long advertiser,long cursor,int limit) {
        var k=key(advertiser);
        var rows=sql.runs(k,null,before(cursor,limit),limit+1);
        return new Page<>(rows.stream().limit(limit).map(row->view(k,row)).toList(),
                rows.size()>limit?rows.get(limit-1).seq():null);
    }
}
