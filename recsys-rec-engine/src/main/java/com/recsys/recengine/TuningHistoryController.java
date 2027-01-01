package com.recsys.recengine;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 只读本进程已加载的缓存，不触发刷新，也不把 Redis 意图当作实例采用。 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name={"recsys.tuning.history","recsys.security.enabled"},havingValue="true")
public class TuningHistoryController {
    private final ResourceAccess access;
    private final DynamicTuningService service;
    private final RecEngineProperties properties;
    private final String boot = UUID.randomUUID().toString();

    public TuningHistoryController(ResourceAccess access, DynamicTuningService service, RecEngineProperties properties) {
        this.access = access;
        this.service = service;
        this.properties = properties;
    }

    record Field(String field, String baseline, String effective, String source) {}
    record Snapshot(long at, List<Field> fields) {}
    record History(String instance, long checkedAt, boolean available, List<Snapshot> snapshots) {}

    /** 对照编排层参数解析，只投影八个公开调参键。 */
    @GetMapping(value="/api/console/operations/tuning-history",produces="application/json")
    public ResponseEntity<History> history(@RequestParam Map<String,String> params) {
        access.require("console_operation","tuning/rec-engine","view");
        if (!params.isEmpty()) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        var f = properties.getFusion();
        var defaults = new LinkedHashMap<String,Object>();
        defaults.put("fusion.pop-debias.beta", f.getPopDebias().getBeta());
        defaults.put("fusion.pop-debias.enabled", f.getPopDebias().isEnabled());
        defaults.put("fusion.calibration.enabled", f.getCalibration().isEnabled());
        defaults.put("fusion.ftrl.enabled", f.getFtrl().isEnabled());
        defaults.put("fusion.ftrl.weight", f.getFtrl().getWeight());
        defaults.put("fusion.bandit.enabled", f.getBandit().isEnabled());
        defaults.put("fusion.bandit.alpha", f.getBandit().getAlpha());
        defaults.put("fusion.bandit.weight", f.getBandit().getWeight());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.history(boot,defaults));
    }
}
