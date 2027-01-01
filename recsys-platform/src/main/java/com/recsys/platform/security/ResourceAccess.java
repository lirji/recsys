package com.recsys.platform.security;

import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.protocol.Consistency;
import com.lrj.authz.protocol.ResourceRef;
import com.lrj.authz.protocol.SubjectRef;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** 仅适用于单组织部署的管理面。资源类型与权限由各领域决定，不信任浏览器提供的组织或角色。 */
@Component
@ConditionalOnClass(AuthzEngine.class)
public class ResourceAccess {
    private final AuthProperties security;
    private final ObjectProvider<AuthzEngine> engines;
    private final String deployment;

    public ResourceAccess(AuthProperties security, ObjectProvider<AuthzEngine> engines,
                          @Value("${recsys.integration.scope:}") String deployment) {
        this.security = security;
        this.engines = engines;
        this.deployment = deployment;
    }

    /** 采集任务与请求共用部署范围，禁止使用空串作为全局命名空间。 */
    public String scope() {
        if (!deployment.matches("[A-Za-z0-9_-]{1,48}")) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return deployment;
    }

    /** 只有网关签发的管理员身份可进入资源判权。 */
    public String actor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!security.isEnabled() || auth == null || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank()) {
            throw new PublicHttpException(ErrorCode.UNAUTHENTICATED);
        }
        if (!"edge".equals(auth.getDetails()) || auth.getAuthorities().stream()
                .noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        }
        if (security.getInternalSecret().isBlank()
                || security.getInternalSecret().equals(new AuthProperties().getInternalSecret())) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return auth.getName();
    }

    /** SpiceDB 对象 ID 不接受冒号和点。固定前缀与独立编码避免分隔符混淆，供授权工具共用。 */
    public static String objectId(String scope, String id) {
        if (scope == null || !scope.matches("[A-Za-z0-9_-]{1,48}") || id == null || id.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(id)) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
        String object = "v1/" + scope + "/" + encoded;
        if (object.length() > 1024) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        return object;
    }

    /** 不缓存成功授权。区分关系不存在与权限服务不可用，二者都不能放行。 */
    public boolean allows(String type, String id, String permission) {
        String subject = actor();
        String resource = objectId(scope(), id);
        try {
            return engines.getObject().check(SubjectRef.user(subject), permission,
                    ResourceRef.of(type, resource), Consistency.fullyConsistent());
        } catch (RuntimeException unavailable) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    /** 已知功能无权访问时显式拒绝。 */
    public void require(String type, String id, String permission) {
        if (!allows(type, id, permission)) throw new PublicHttpException(ErrorCode.FORBIDDEN);
    }

    /** 画像、诊断、兴趣变更和旧行为上报分别授予，禁止借调试用户代替当前主体。 */
    public boolean userAction(long id,String action) {
        return id>0 && allows("console_user",Long.toString(id),action);
    }

    /** 旧数组入口先核完整批，避免前半批产生业务效果后才遇到未授权对象。 */
    public boolean behaviorBatch(java.util.List<com.recsys.common.dto.BehaviorEvent> events) {
        return events!=null && !events.isEmpty() && events.size()<=1000
                && events.stream().noneMatch(java.util.Objects::isNull)
                && events.stream().map(com.recsys.common.dto.BehaviorEvent::userId).distinct()
                        .allMatch(id->userAction(id,"report"));
    }
}
