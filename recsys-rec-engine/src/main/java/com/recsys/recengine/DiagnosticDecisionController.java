package com.recsys.recengine;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import static com.recsys.recengine.DiagnosticComparisons.*;

/** 仅在专用鉴权部署开放合成对照，四个开关缺一即不注册。 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name={"recsys.security.enabled","recsys.debug.decisions.enabled",
        "recsys.debug.decisions.extended","recsys.debug.decisions.isolation-required"},havingValue="true")
public class DiagnosticDecisionController implements AutoCloseable {
    private final DiagnosticWorkers workers;
    private final DiagnosticModel model;
    private static final Logger AUDIT = LoggerFactory.getLogger("diagnostic.audit");
    private final DiagnosticAccess access;
    private final DiagnosticHistory history = new DiagnosticHistory(Clock.systemUTC());
    private final Semaphore slots = new Semaphore(8);
    private long minute;
    private int requests;

    public DiagnosticDecisionController(ResourceAccess resources,long subject,String version) {
        this(resources,subject,version,DiagnosticModel.ABSENT,16,500);
    }

    @org.springframework.beans.factory.annotation.Autowired
    DiagnosticDecisionController(ResourceAccess resources,
            @Value("${recsys.debug.decisions.test-user}") long subject,
            @Value("${recsys.feature.release}") String version,
            DiagnosticModel model,
            @Value("${recsys.debug.decisions.threads:16}") int threads,
            @Value("${recsys.debug.decisions.timeout-ms:500}") long timeoutMs) {
        this.model = model;
        access = new DiagnosticAccess(resources,subject,version,model);
        workers = new DiagnosticWorkers(threads,timeoutMs);
    }

    @jakarta.annotation.PreDestroy
    @Override public void close() { workers.close(); }

    /** 诊断请求独占配额，避免触碰正式流量计数。 */
    private synchronized boolean admit() {
        long now = System.currentTimeMillis()/60000;
        if (now > minute) { minute = now; requests = 0; }
        if (requests >= 120 || !slots.tryAcquire()) return false;
        requests++;
        return true;
    }

    @PostMapping(value="/api/debug/decisions",produces="application/json",params={"mode","mode!=recall"})
    public Object decide(HttpServletRequest request) {
        long start = System.nanoTime();
        String operation = "invalid", owner = "-", mode = "-";
        UUID batch = null;
        int status = 503;
        boolean admitted = false;
        try {
            String query = request.getQueryString();
            DiagnosticRequest.require("mode=capabilities".equals(query) || "mode=compare".equals(query)
                    || "mode=history".equals(query));
            operation = query.substring(5);
            admitted = admit();
            if (!admitted) throw new PublicHttpException(ErrorCode.TOO_MANY_REQUESTS);
            var grant = access.current();
            owner = grant.owner();
            var body = DiagnosticRequest.read(request,query);
            Object result;
            switch (operation) {
                case "capabilities" -> {
                    fields(body);
                    result = grant.capabilities();
                }
                case "history" -> {
                    fields(body,"batchId");
                    String id = text(body,"batchId");
                    DiagnosticRequest.require(id.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"));
                    batch = UUID.fromString(id);
                    var previous = history.get(grant,batch);
                    mode = previous.get("mode").textValue();
                    result = previous;
                }
                default -> {
                    var response = compare(grant,body,workers,model);
                    batch = response.batchId();
                    mode = response.mode();
                    result = response;
                }
            }
            access.recheck(grant);
            if (result instanceof Batch created) history.save(grant,created);
            status = 200;
            return result;
        } catch (PublicHttpException failure) {
            status = failure.getStatusCode().value();
            throw failure;
        } finally {
            if (admitted) slots.release();
            AUDIT.info("operation={} object={} batch={} mode={} status={} elapsedUs={}",
                    operation,owner,batch,mode,status,(System.nanoTime()-start)/1000);
        }
    }
}
