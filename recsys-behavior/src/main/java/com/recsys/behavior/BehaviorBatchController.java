package com.recsys.behavior;

import com.recsys.behavior.events.ControlledBehavior;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.recsys.platform.web.PersonalRequests.*;

/** 有号批量上报。先核对整批身份和权限，再逐项交给可靠受理事务。 */
@RestController
@EnableConfigurationProperties(BehaviorBatchController.Settings.class)
public class BehaviorBatchController {
    private static final Logger log = LoggerFactory.getLogger(BehaviorBatchController.class);

    /** 授权清单由部署方按网关主体提供，未配置时没有任何默认授权。 */
    @ConfigurationProperties("recsys.behavior.v2")
    public record Settings(boolean enabled, Map<String, Permission> grants) {}
    public record Permission(long userId, Set<Long> itemIds) {}

    public record Reply(Data data) {}
    public record Data(int total, List<Item> results) {}
    public record Item(int index, String clientEventId, String status, String reasonCode) {}

    private final BehaviorService service;
    private final AuthProperties security;
    private final Settings settings;
    private final String scope;

    public BehaviorBatchController(BehaviorService service, AuthProperties security, Settings settings,
                                   @Value("${recsys.integration.scope:}") String scope) {
        this.service = service;
        this.security = security;
        this.settings = settings;
        this.scope = scope;
    }

    /** 仅接受内部令牌过滤器已验签的 edge 登录，禁止直接使用客户端身份头、演示用户或服务令牌。 */
    private String producer() {
        if (!settings.enabled()) throw missing();
        if (!security.isEnabled() || security.getInternalSecret().isBlank()
                || security.getInternalSecret().equals(new AuthProperties().getInternalSecret())
                || !scope.matches("[A-Za-z0-9_-]{1,48}") || !service.controlledAvailable()) throw unavailable();
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null
                || "anonymousUser".equals(auth.getName())) throw new PublicHttpException(ErrorCode.UNAUTHENTICATED);
        String subject = auth.getName();
        if (!"edge".equals(auth.getDetails()) || subject.isBlank() || subject.length() > 200
                || !subject.equals(subject.strip()) || Set.of("admin", "advertiser", "user").contains(subject)
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_BEHAVIOR_REPORT".equals(a.getAuthority()))) {
            throw denied();
        }
        return subject;
    }

    /** 结果按原索引返回；未确认的项只能按原号重投，不在入口自动重试。 */
    @PostMapping(value = "/api/behavior/v2/batch", consumes = "application/json", produces = "application/json")
    public ResponseEntity<Reply> report(HttpServletRequest request) {
        String subject = producer();
        Permission permission = settings.grants() == null ? null : settings.grants().get(subject);
        if (permission == null || permission.itemIds() == null) throw denied();
        var events = BehaviorBatchInput.read(request);
        for (var entry : events) {
            var event = entry.event();
            if (event.userId() != permission.userId() || !permission.itemIds().contains(event.itemId())) throw denied();
        }

        // 仅复用本次核权后已确认的完整输入。同号异义、未确认项和下一批仍须访问权威库。
        var confirmed = new HashSet<ControlledBehavior>();
        var results = new ArrayList<Item>(events.size());
        for (var entry : events) {
            var grant = new ControlledBehavior.Grant(scope, subject, permission.userId(), entry.event().itemId());
            results.add(accept(results.size(), grant, entry, confirmed));
        }
        return response(new Reply(new Data(events.size(), results)), false);
    }

    private Item accept(int index, ControlledBehavior.Grant grant, ControlledBehavior entry,
                        Set<ControlledBehavior> confirmed) {
        try {
            var result = confirmed.contains(entry) ? ControlledBehavior.Result.DUPLICATE
                    : service.recordControlled(grant, entry);
            if (result == ControlledBehavior.Result.ACCEPTED || result == ControlledBehavior.Result.DUPLICATE) {
                confirmed.add(entry);
            }
            String reason = switch (result) {
                case ACCEPTED -> "COMMITTED";
                case DUPLICATE -> "ALREADY_COMMITTED";
                case CONFLICT -> "INTENT_MISMATCH";
                case REJECTED -> "INVALID_EVENT";
            };
            return new Item(index, entry.clientEventId(), result.code(), reason);
        } catch (RuntimeException uncertain) {
            // 可能在提交后才丢失确认。只记录异常分类，防止数据库参数出现在日志和回执中。
            log.warn("行为受理待确认 index={} type={}", index, uncertain.getClass().getSimpleName());
            return new Item(index, entry.clientEventId(), "UNKNOWN", "RETRY_SAME_ID");
        }
    }
}
