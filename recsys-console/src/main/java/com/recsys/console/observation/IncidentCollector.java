package com.recsys.console.observation;

import com.recsys.console.diagnosis.DiagnosisReport;
import com.recsys.console.diagnosis.DiagnosisService;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import static com.recsys.console.observation.ObservationGuard.verify;

/** 独立采集，不由页面读取触发。清单键必须稳定且一一对应值班范围。 */
@Component
@EnableScheduling
@ConditionalOnProperty(name={"recsys.console.observation.incidents","recsys.console.observation.collect"}, havingValue="true")
public class IncidentCollector {
    private final ObservationSettings settings;
    private final ResourceAccess access;
    private final DiagnosisService diagnosis;
    private final ObservationMapper mapper;
    private final TransactionTemplate tx;
    private final AuthProperties security;

    public IncidentCollector(ObservationSettings settings, ResourceAccess access, DiagnosisService diagnosis,
                             ObservationMapper mapper, PlatformTransactionManager manager, AuthProperties security) {
        this.settings = settings;
        this.access = access;
        this.diagnosis = diagnosis;
        this.mapper = mapper;
        this.security = security;
        tx = new TransactionTemplate(manager);
        tx.setTimeout(4);
    }

    /** 采样时隙只用整分钟。重复调度、中途恢复和晚到信号在检查键锁下仲裁。 */
    @Scheduled(fixedDelay=60000)
    public void sample() {
        if (!security.isEnabled()) return;
        var scope = access.scope();
        DiagnosisReport snapshot = diagnosis.signalSnapshot();
        for (var check : snapshot.checks()) {
            if (settings.checks().contains(check.key())) {
                tx.executeWithoutResult(s -> accept(scope, check, snapshot.checkedAt()));
            }
        }
    }

    private void accept(String scope, DiagnosisReport.Check check, long time) {
        long slot = time / 60000;
        String key = check.key();
        mapper.ensureCursor(scope,key);
        if (mapper.lockCursor(scope,key) >= slot) return;
        verify(mapper.signal(scope,key,slot,time,check.status().code()) == 1);
        verify(mapper.advance(scope,key,slot) == 1);
        String severity = switch (check.status()) {
            case FAIL -> "ERROR";
            case WARN -> "WARN";
            default -> null;
        };
        // PASS / INFO / 丢失样本都不是人工恢复凭证。
        if (severity == null) return;
        var current = mapper.active(scope,key);
        if (current != null) {
            String version = severity.equals(current.severity()) ? current.version() : UUID.randomUUID().toString();
            verify(mapper.observe(scope,current.incidentId(),time,severity,version) == 1);
            return;
        }
        String id = UUID.randomUUID().toString();
        String source = key.split(":",2)[0];
        String version = UUID.randomUUID().toString();
        verify(mapper.open(scope,new ObservationMapper.Row(id,key,source,severity,"OPEN",time,time,null,null,version)) == 1);
        verify(mapper.append(scope,id,time,"OPEN","系统",null) == 1);
        verify(mapper.audit(scope,"system","OPEN",id,null,null,version,"COMPLETED") == 1);
    }
}
