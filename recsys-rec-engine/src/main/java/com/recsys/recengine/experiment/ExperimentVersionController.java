package com.recsys.recengine.experiment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import com.recsys.recengine.persistence.mapper.primary.ExperimentVersionMapper.Receipt;
import java.util.Map;

/** 版本管理与命令查询独立于新写开关。 */
@RestController
@RequestMapping(value="/api/experiment",produces="application/json")
@PreAuthorize("hasRole('ADMIN')")
@ConditionalOnProperty(name="recsys.experiment.versions.enabled",havingValue="true")
public class ExperimentVersionController {
    private final ExperimentAuthority authority;
    public ExperimentVersionController(ExperimentAuthority authority) { this.authority=authority; }
    /** 原子读取当前版本、可用动作和最近版本。 */
    @GetMapping("/versions")
    public Map<String,Object> current() { return authority.current(true); }
    /** 只读已发布快照。 */
    @GetMapping("/versions/{version}")
    public Map<String,Object> version(@PathVariable String version) { return authority.version(version); }
    /** 按原编号查询，不触发任何续办。 */
    @GetMapping("/commands/{commandId}")
    public Receipt receipt(@PathVariable String commandId) {
        VersionPayload.checkCommandId(commandId);
        return authority.receipt(commandId);
    }
    /** 提交失败不允许拆成旧写。 */
    @PostMapping(value="/commands",consumes="application/json")
    public Receipt submit(@RequestBody byte[] payload) { return authority.submit(payload); }
    /** 依赖异常不表示原提交一定失败。 */
    @ExceptionHandler({DataAccessException.class,TransactionException.class})
    public ResponseEntity<ApiError> unavailable(HttpServletRequest request) {
        return ResponseEntity.status(503).body(ApiError.of(ErrorCode.SERVICE_UNAVAILABLE,request.getRequestURI(),null));
    }
}
