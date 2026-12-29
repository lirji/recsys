package com.recsys.console.jobs;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.jobs.ConsoleJobMapper.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.recsys.console.jobs.JobPages.*;

/** 任务页仅能访问部署范围内登记的管线。每次查询和同号重放均重新判权。 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name="recsys.console.jobs.enabled",havingValue="true")
@RequestMapping(value="/api/console",produces="application/json")
public class JobConsoleController {
    private static final Set<String> FIELDS=Set.of("action","pipeline","planId","datasetId","window","runId","expectedVersion");
    private static final Map<String,String> ACTIONS=Map.of("VALIDATE","validate","RUN","run","RESUME","resume","CANCEL","cancel");
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JobConsoleStore store;
    private final ResourceAccess access;
    private final JobPages pages;
    private final boolean commandsEnabled;

    public JobConsoleController(JobConsoleStore store,ResourceAccess access,StringRedisTemplate redis,
                                @org.springframework.beans.factory.annotation.Value("${recsys.console.jobs.commands:false}") boolean commandsEnabled) {
        this.commandsEnabled=commandsEnabled;
        this.store=store;
        this.access=access;
        this.pages=new JobPages(redis,store);
    }

    record Detail(Job run,List<Step> steps,List<Attempt> attempts,boolean moreAttempts,List<Metric> metrics) {}

    /** 投递响应丢失与只读依赖不可用均返回可回查的临时错误，不泄露数据库明细。 */
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class})
    public ResponseEntity<com.recsys.platform.web.ApiError> dependency() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(
                com.recsys.platform.web.ApiError.of(ErrorCode.SERVICE_UNAVAILABLE,"/api/console/jobs",null));
    }

    private String authorize(String permission) {
        access.require("pipeline",PIPELINE,permission);
        return access.scope();
    }

    /** 只返回本次可用动作，实际提交再次检查。关闭写入时仍可读历史回执。 */
    @GetMapping("/job-access")
    public ResponseEntity<List<String>> actions() {
        String scope=authorize("view");
        List<String> actions=commandsEnabled ? ACTIONS.entrySet().stream()
                .filter(entry -> access.allows("pipeline",PIPELINE,entry.getValue())).map(Map.Entry::getKey).sorted().toList()
                : List.of();
        store.audit(scope,access.actor(),"actions",PIPELINE);
        return ok(actions);
    }

    /** 查询受控计划。客户端只持引用，不能登记可执行文件。 */
    @GetMapping("/job-plans")
    public ResponseEntity<Page<Plan>> plans(@RequestParam MultiValueMap<String,String> args) {
        String scope=authorize("view");
        return ok(pages.page(scope,access.actor(),"plans",args,store.mapper::plans));
    }

    /** 查询运行列表，带上读取时的质量阻断状态。 */
    @GetMapping("/jobs")
    public ResponseEntity<Page<Job>> jobs(@RequestParam MultiValueMap<String,String> args) {
        String scope=authorize("view");
        return ok(pages.page(scope,access.actor(),"jobs",args,store.mapper::runs));
    }

    /** 返回步骤、尝试、检查点摘要和质量证据，不返回原始样本或异常栈。 */
    @GetMapping("/jobs/{id}")
    public ResponseEntity<Detail> detail(@PathVariable String id,@RequestParam MultiValueMap<String,String> args) {
        String scope=authorize("view");
        input(args.isEmpty());
        var key=uuid(id);
        return ok(store.tx.execute(s -> {
            var job=store.mapper.job(scope,key);
            if (job==null) throw missing();
            var attempts=store.mapper.attempts(scope,key);
            var steps=store.mapper.steps(scope,key);
            var metrics=store.mapper.metrics(scope,key);
            store.audit(scope,access.actor(),"view",id);
            return new Detail(job,steps,attempts.stream().limit(100).toList(),attempts.size()>100,metrics);
        }));
    }

    /** 当前管理员在此范围投递的命令，可用于页面刷新后的受理回查。 */
    @GetMapping("/job-commands")
    public ResponseEntity<Page<Receipt>> commands(@RequestParam MultiValueMap<String,String> args) {
        String scope=authorize("view");
        String actor=access.actor();
        return ok(pages.page(scope,actor,"receipts",args,q -> store.mapper.receipts(q,actor)));
    }

    /** 未观察到回执不能证明请求未提交，查询结果只对同一主体可见。 */
    @GetMapping("/job-commands/{id}")
    public ResponseEntity<Receipt> receipt(@PathVariable String id,@RequestParam MultiValueMap<String,String> args) {
        String scope=authorize("view");
        input(args.isEmpty());
        String actor=access.actor();
        var found=store.mapper.receipt(scope,uuid(id));
        if (found==null || !actor.equals(found.actor())) throw missing();
        store.audit(scope,actor,"receipt",id);
        return response(found);
    }

    /** 返回 202 表示意图已可靠提交。实际履行只能由执行器确认。 */
    @PutMapping(value="/job-commands/{id}",consumes="application/json")
    public ResponseEntity<Receipt> submit(@PathVariable String id,HttpServletRequest http) {
        String scope=authorize("view");
        if (!commandsEnabled) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        input(http.getParameterMap().isEmpty());
        String actor=access.actor();
        JsonNode node=read(http);
        String action=text(node,"action");
        input(ACTIONS.containsKey(action) && PIPELINE.equals(text(node,"pipeline")));
        authorize(ACTIONS.get(action));
        String pin=text(node,"planId"), dataset=text(node,"datasetId"),window=text(node,"window");
        instant(window);
        input(pin.matches("[0-9a-f]{64}") && dataset.matches("[0-9a-f]{64}"));
        String version=text(node,"expectedVersion");
        input(version.matches("0|[1-9][0-9]{0,17}"));
        UUID run=node.has("runId")?uuid(text(node,"runId")):null;
        boolean existing=action.equals("CANCEL") || action.equals("RESUME");
        input(existing==(run!=null) && existing!=version.equals("0"));
        var request=new Request(scope,uuid(id),actor,action,pin,run,Long.parseLong(version),
                digest(String.join("|",action,PIPELINE,pin,dataset,window,String.valueOf(run),version)));
        return response(store.tx.execute(s -> accept(request,dataset,window)));
    }

    private Receipt accept(Request intent,String dataset,String window) {
        var previous=store.mapper.receipt(intent.scope(),intent.id());
        if (previous==null) {
            var plan=store.mapper.plan(intent.scope(),intent.planId(),intent.actor());
            if (plan==null || !PIPELINE.equals(plan.pipeline())) throw missing();
            if (!dataset.equals(plan.datasetId()) || !window.equals(plan.window())) throw conflict();
            if (intent.runId()!=null && (!intent.runId().toString().equals(plan.runId())
                    || intent.version()!=Long.parseLong(plan.version()))) throw conflict();
            if ("RUN".equals(intent.action()) && (!plan.validated() || plan.runId()!=null)) throw conflict();
            if ("CANCEL".equals(intent.action()) && !"RUNNING".equals(plan.state())) throw conflict();
            if ("RESUME".equals(intent.action())) {
                var run=store.mapper.job(intent.scope(),intent.runId());
                if (run==null || !("FAILED".equals(run.state()) || "RUNNING".equals(run.state()) && run.expired())) throw conflict();
            }
            store.mapper.submit(intent);
            previous=store.mapper.receipt(intent.scope(),intent.id());
        }
        if (previous==null) throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        if (!intent.actor().equals(previous.actor()) || !intent.fingerprint().equals(previous.fingerprint())) throw conflict();
        store.audit(intent.scope(),intent.actor(),intent.action(),intent.id().toString());
        return previous;
    }

    private static JsonNode read(HttpServletRequest request) {
        try {
            byte[] body=request.getInputStream().readNBytes(4097);
            if (body.length>4096) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            JsonNode node=JSON.readTree(body);
            input(node!=null && node.isObject());
            node.fieldNames().forEachRemaining(k -> input(FIELDS.contains(k)));
            return node;
        } catch (IOException invalid) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    }

    private static String text(JsonNode node,String field) {
        input(node.path(field).isTextual() && !node.get(field).textValue().isBlank());
        return node.get(field).textValue();
    }
    private static ResponseEntity<Receipt> response(Receipt r) {
        int code=Set.of("ACCEPTED","RUNNING").contains(r.state())?202:200;
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).body(r);
    }
    private static <T> ResponseEntity<T> ok(T body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }
    private static PublicHttpException missing() { return new PublicHttpException(ErrorCode.NOT_FOUND); }
}
