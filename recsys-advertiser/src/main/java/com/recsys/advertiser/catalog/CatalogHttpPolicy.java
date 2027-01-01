package com.recsys.advertiser.catalog;

import com.recsys.advertiser.AdController;
import com.recsys.advertiser.AdvertiserController;
import com.recsys.advertiser.BidwordController;
import com.recsys.advertiser.CreativeController;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;

import static com.recsys.advertiser.catalog.CatalogWriteRouter.*;

/** 拦截器不依赖可靠写 Bean 的装配，确保带命令头的旧节点绝不会执行旧写。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class CatalogHttpPolicy implements HandlerInterceptor, WebMvcConfigurer {
    private static final Set<Class<?>> CONTROLLERS = Set.of(
            AdController.class, AdvertiserController.class, CreativeController.class, BidwordController.class);

    private final CatalogProperties properties;
    private final ObjectProvider<CatalogRuntimeBinding> bindings;
    private final AdvertiserAuthz authz;
    private final AuthProperties security;
    private final ResourceAccess access;
    private final boolean strict;

    public CatalogHttpPolicy(CatalogProperties properties, ObjectProvider<CatalogRuntimeBinding> bindings,
                             AdvertiserAuthz authz, AuthProperties security, ResourceAccess access,
                             @Value("${recsys.ad.catalog.strict-headers:false}") boolean strict) {
        this.properties = properties;
        this.bindings = bindings;
        this.authz = authz;
        this.security = security;
        this.access = access;
        this.strict = strict;
    }

    /** 以最终匹配的控制器判断目录写，不通过字符串猜测路径。 */
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    /** 阻止使用默认内部密钥、未绑定组织或旁路身份查询新目录。 */
    public String subject() {
        if (!security.isEnabled() || security.getInternalSecret().isBlank()
                || new AuthProperties().getInternalSecret().equals(security.getInternalSecret())) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        access.scope();
        return authz.strictCatalogActor();
    }

    /** 保留授权查询，拒绝旧无头写入；严格模式每次写入重新检查双库，不能凭预检缓存放行。 */
    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        boolean headers = request.getHeader(COMMAND_HEADER) != null || request.getHeader(OWNER_HEADER) != null;
        if (!(handler instanceof HandlerMethod method)) return true;
        Class<?> target = method.getMethod().getDeclaringClass();
        if(target==CampaignController.class && "PUT".equals(request.getMethod())) {
            validateHeaders(request,false);
            if(!strict || !properties.enabled()) throw new PublicHttpException(ErrorCode.CATALOG_NOT_READY);
            subject();
            verify();
            return true;
        }
        // 查询也要求真实网关身份与强制归属校验，禁止 disabled/shadow 退化为全量可读。
        if (target == CatalogCommandController.class ||
                CONTROLLERS.contains(target) && Set.of("GET","HEAD").contains(request.getMethod()) && !headers) subject();
        if (!CONTROLLERS.contains(target) || !Set.of("PUT", "POST", "DELETE").contains(request.getMethod())) {
            if (headers) throw badRequest();
            return true;
        }
        if (!strict && !headers) throw new PublicHttpException(ErrorCode.CATALOG_NOT_READY);
        boolean root = target == AdvertiserController.class && "POST".equals(request.getMethod());
        validateHeaders(request, root);
        // 仅接受会进入命令载荷的查询参数，防止异参因 Spring 忽略未知参数而错误重放。
        Set<String> params = switch (method.getMethod().getName()) {
            case "setStatus" -> Set.of("status");
            case "review" -> Set.of("decision", "reason", "expectedVersion");
            default -> Set.of();
        };
        if (!params.containsAll(request.getParameterMap().keySet())) throw badRequest();
        Object path = request.getAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (!root && path instanceof java.util.Map<?,?> ids) {
            Object expected = target == AdvertiserController.class ? ids.get("id") : ids.get("advertiserId");
            if (expected != null && !expected.equals(request.getHeader(OWNER_HEADER))) throw badRequest();
        }
        // 关闭新准入后仍须允许受权主体核对已完成的原号。路由器查重后再决定是否准入。
        if (!strict || !properties.enabled()) {
            throw new PublicHttpException(ErrorCode.CATALOG_NOT_READY);
        }
        subject();
        verify();
        return true;
    }

    static void validateHeaders(HttpServletRequest request, boolean root) {
        var commands = Collections.list(request.getHeaders(COMMAND_HEADER));
        var owners = Collections.list(request.getHeaders(OWNER_HEADER));
        if (commands.size() != 1 || owners.size() != (root ? 0 : 1)) throw badRequest();
        try {
            String id = commands.getFirst();
            if (!UUID.fromString(id).toString().equalsIgnoreCase(id)) throw badRequest();
            if (!root && !Long.toString(Long.parseLong(owners.getFirst())).equals(owners.getFirst())) throw badRequest();
            if (!root && Long.parseLong(owners.getFirst()) <= 0) throw badRequest();
        } catch (IllegalArgumentException invalid) {
            throw badRequest();
        }
        if (request.getParameterMap().values().stream().anyMatch(values -> values.length != 1)) throw badRequest();
    }

    private static PublicHttpException badRequest() {
        return new PublicHttpException(ErrorCode.VALIDATION_FAILED);
    }

    private void verify() {
        try {
            bindings.getObject().verify(true);
        } catch (RuntimeException unavailable) {
            throw new PublicHttpException(ErrorCode.CATALOG_NOT_READY);
        }
    }

    /** 就绪信号只描述部署状态，不向客户端授予写权限。 */
    public Capabilities capabilities() {
        subject();
        if (!authz.allowsPlatform("administrate") && !authz.allowsPlatform("review")
                && authz.catalogOwners(5000).isEmpty()) {
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        }
        if (properties.enabled()) verify();
        return new Capabilities(properties.enabled(), strict && properties.enabled() && properties.admissionEnabled(), strict);
    }

    public record Capabilities(boolean reliable, boolean admission, boolean strictHeaders) {}
}
