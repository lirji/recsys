package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper;
import com.recsys.offline.persistence.mapper.jobs.ReleaseQualityMapper;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.recsys.offline.ReleaseAuditPlan.require;

/** 固定计划准入。禁止通过参数转调旧 DAG、清场导入、脚本或任意数据库。 */
public final class ReleaseAuditJob implements OfflineJob {
    static final String NAME = "release-audit";
    static final String WORKER = "release-worker";
    private static final Set<String> OPTIONS = Set.of("job","action","plan-sha256","expected-version");
    private final Environment env;
    private final String scope;
    private final Path directory;
    record Receipt(String state, UUID runId, long version, Boolean baseReady, List<String> blocked) {}

    public ReleaseAuditJob(Environment env) {
        this.env = env;
        this.scope = env.getProperty("JOBS_SCOPE","");
        this.directory = Path.of(env.getProperty("JOBS_PLAN_DIR",""));
        require(scope.matches("[a-zA-Z0-9_-]{1,48}") && directory.isAbsolute() && directory.normalize().equals(directory));
    }

    @Override public String name() { return NAME; }

    /** 默认只展开依赖，不连库，不产生运行。 */
    @Override public void run(ApplicationArguments args) throws Exception {
        require(args.getNonOptionArgs().isEmpty() && OPTIONS.containsAll(args.getOptionNames()));
        String action=JobArguments.text(args,"action","VALIDATE");
        if (Set.of("DRAIN","CONTROL").contains(action)) {
            require(!args.containsOption("plan-sha256") && !args.containsOption("expected-version"));
            String state=drain("CONTROL".equals(action));
            LoggerFactory.getLogger(ReleaseAuditJob.class).info("命令处理结束 state={}",state);
            if ("REJECTED".equals(state) || "PAUSED".equals(state)) throw new PublicErrorException(ErrorCode.JOB_EXECUTION_FAILED);
            return;
        }
        var receipt = execute(action,JobArguments.text(args,"plan-sha256",""),
                JobArguments.longInteger(args,"expected-version",0),"cli");
        if (Boolean.FALSE.equals(receipt.baseReady())) throw new PublicErrorException(ErrorCode.JOB_DATA_QUALITY_INCOMPLETE);
    }

    JobDatabase database() throws Exception {
        return JobDatabase.connect(env.getProperty("JOBS_JDBC_URL"),env.getProperty("JOBS_DB_USER"),
                env.getProperty("JOBS_DB_PASSWORD"));
    }

    String drain(boolean control) throws Exception {
        return new JobCommandQueue(database(),scope,this).drain(control);
    }

    int expireAlerts() throws Exception {
        var db = database();
        return db.tx.execute(s -> db.sql.getMapper(ReleaseQualityMapper.class).expire(scope));
    }

    Receipt execute(String action,String id,long version,String trigger) throws Exception {
        var audit = ReleaseAuditPlan.read(directory,id);
        require(audit.scope().equals(scope) && Set.of("REGISTER","VALIDATE","RUN","RESUME","CANCEL").contains(action)
                && (Set.of("RESUME","CANCEL").contains(action) ? version>0 : version==0));
        if (audit.schemaVersion()==2 && Set.of("VALIDATE","REGISTER").contains(action))
            require(FeatureParityJob.verify(directory,audit).passed());
        JobRunService.validate(ReleaseAuditWork.STEPS);
        var log = LoggerFactory.getLogger(ReleaseAuditJob.class);
        if (action.equals("VALIDATE")) {
            log.info("预检通过 plan={} steps={}",id,ReleaseAuditWork.STEPS);
            return new Receipt("VALIDATED",null,0,null,List.of());
        }
        var db = database();
        var service = new JobRunService(db,180);
        if ("REGISTER".equals(action)) {
            require("cli".equals(trigger));
            service.register(audit.key(id));
            log.info("已登记受控计划 plan={}",id);
            return new Receipt("REGISTERED",null,0,null,List.of());
        }
        JobRunService.Result result;
        if ("CANCEL".equals(action)) {
            result = service.cancel(id,version);
        } else {
            require(audit.businessWindow()<=db.sql.getMapper(JobRunMapper.class).epoch());
            var work = new ReleaseAuditWork(id,audit,db,new ReleaseChecks(audit,directory,env));
            result = service.execute(work,"RESUME".equals(action),version,trigger);
        }
        var quality = db.sql.getMapper(ReleaseQualityMapper.class);
        boolean done = "SUCCEEDED".equals(result.state());
        var receipt = new Receipt(result.state(),result.runId(),result.version(),
                done ? quality.baseReady(result.runId()) : null,done ? quality.blocked(result.runId()) : List.of());
        log.info("离线回执 plan={} result={}",id,receipt);
        return receipt;
    }
}
