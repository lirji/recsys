package com.recsys.recengine.experiment;

import com.recsys.common.error.ErrorCode;


import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 保留旧快照读取。旧客户端即使回退构建也不能绕过版本命令修改 Redis。 */
@RestController
@RequestMapping("/api/experiment")
@PreAuthorize("hasRole('ADMIN')")   // P0 纵深防御:除网关粗粒度 RBAC 外,服务侧再校验管理员身份
public class ExperimentAdminController {


    private final ExperimentOverrideService override;
    private final ExperimentProperties props;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ExperimentAuthority versions;

    public ExperimentAdminController(ObjectProvider<StringRedisTemplate> redisProvider,
                                     ExperimentOverrideService override, ExperimentProperties props) {

        this.override = override;
        this.props = props;
    }

    /** 读取实际覆盖配置，供写入结果不确定时核对。 */
    @GetMapping
    @PreAuthorize("hasRole('ADMIN') and @resourceAccess.allows('experiment','current','view')")
    public Map<String, Object> current() {
        if (versions != null) {
            try { return versions.current(false); }
            catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException error) {
                throw new com.recsys.platform.web.PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        boolean staticEnabled = props.isEnabled();
        Boolean globalOv = override.globalEnabled();
        out.put("staticEnabled", staticEnabled);
        out.put("enabled", globalOv != null ? globalOv : staticEnabled);
        Map<String, Object> layers = new LinkedHashMap<>();
        props.getLayers().forEach((name, cfg) -> {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("salt", cfg.getSalt());
            Boolean layerOv = override.layerEnabled(name);
            l.put("enabled", layerOv != null ? layerOv : Boolean.TRUE);
            Map<String, Integer> vs = new LinkedHashMap<>();
            if (cfg.getVariants() != null) {
                cfg.getVariants().forEach(v -> {
                    Integer wOv = override.variantWeight(name, v.getName());
                    vs.put(v.getName(), wOv != null ? wOv : v.getWeight());
                });
            }
            l.put("variants", vs);
            layers.put(name, l);
        });
        out.put("staticLayers", layers);
        out.put("overrides", override.snapshot());
        return out;
    }

    /** 保留路径以明确告知旧客户端冲突，关闭版本功能也不得降级直写。 */
    @PostMapping("/enabled")
    public Map<String, Object> setGlobalEnabled(@RequestParam boolean value) {
        throw retired();
    }

    @PostMapping({"/{layer}/enabled", "/{layer}/{variant}/weight"})
    public void rejectLayerChange() {
        throw retired();
    }

    @DeleteMapping("/override")
    public Map<String, Object> clear() {
        throw retired();
    }

    private static com.recsys.platform.web.PublicHttpException retired() {
        return new com.recsys.platform.web.PublicHttpException(ErrorCode.CONFLICT);
    }
}
