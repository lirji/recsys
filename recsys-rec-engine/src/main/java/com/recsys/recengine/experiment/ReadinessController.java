package com.recsys.recengine.experiment;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 模型就绪查询与实验采用同一部署范围和逐次资源授权，不接收请求侧 scope。 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(prefix="recsys.experiment.versions", name={"enabled","model-admission"}, havingValue="true")
public class ReadinessController {
    private final ExperimentAuthority authority;

    public ReadinessController(ExperimentAuthority authority) { this.authority=authority; }

    /** 仅暴露本宿主支持的策略，避免把其他模型误标为已验证。 */
    @GetMapping(value="/api/console/readiness",produces="application/json")
    public Map<String,Object> readiness(@RequestParam(defaultValue="rec-engine") String host,
                                        @RequestParam(defaultValue="onnx") String strategy,
                                        @RequestParam(required=false) Long asOf) {
        if (!"rec-engine".equals(host) || !"onnx".equals(strategy)) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        return authority.readiness(asOf);
    }
}
