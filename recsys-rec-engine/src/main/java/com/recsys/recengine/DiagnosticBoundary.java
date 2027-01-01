package com.recsys.recengine;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 以实际匹配的处理器识别业务入口。专用部署关停诊断后仍然拒绝旧试跑。 */
@Configuration(proxyBeanMethods = false)
public class DiagnosticBoundary implements WebMvcConfigurer, HandlerInterceptor {
    private final boolean isolated;

    public DiagnosticBoundary(@Value("${recsys.debug.decisions.isolation-required:false}") boolean isolated) {
        this.isolated = isolated;
    }

    /** 只在扩展部署装配计算能力，不向诊断控制器传入完整在线排序服务。 */
    @org.springframework.context.annotation.Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name={"recsys.security.enabled",
            "recsys.debug.decisions.enabled","recsys.debug.decisions.extended",
            "recsys.debug.decisions.isolation-required"},havingValue="true")
    DiagnosticModel diagnosticModel(org.springframework.beans.factory.ObjectProvider<com.recsys.rank.OnnxRankService> services) {
        var service = services.getIfAvailable();
        return service == null ? DiagnosticModel.ABSENT : new DiagnosticModel(service::identity,service::predictSnapshot);
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    /** 在参数绑定和业务编排前拒绝旧入口，独立沙箱不受此开关影响。 */
    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) return true;
        Class<?> type = method.getBeanType();
        if (DebugPreviewController.class.isAssignableFrom(type) && !isolated)
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        boolean delivery = RecommendController.class.isAssignableFrom(type)
                || SearchAdsController.class.isAssignableFrom(type);
        // MVC 会让 HEAD 复用 GET 处理器，但无响应正文的请求不能算作交付。
        if (delivery && (isolated || "HEAD".equals(request.getMethod())))
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        // 非隔离部署仍提供普通交付。未声明的调试参数会被 MVC 忽略，必须在触发投放前拒绝。
        if (delivery && "GET".equals(request.getMethod())) {
            String explain = single(request,"explain");
            var strategy = StrategyOverride.of(single(request,"rankStrategy"),single(request,"rerankStrategy"),
                    single(request,"recallChannels"));
            boolean preview = explain != null && !explain.isBlank()
                    && !java.util.Set.of("false","off","no","0").contains(explain.trim().toLowerCase(java.util.Locale.ROOT));
            if (preview || strategy != null) {
                response.setHeader("Cache-Control","no-store");
                if (SearchAdsController.class.isAssignableFrom(type)
                        || strategy != null && !"recommend".equals(method.getMethod().getName()))
                    throw new PublicHttpException(ErrorCode.FORBIDDEN);
            }
        }
        if (request.getRequestURI().startsWith("/api/debug/")) response.setHeader("Cache-Control", "no-store");
        return true;
    }

    /** 防止多值或数组别名在不同绑定器中被折叠为普通请求。 */
    private static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (request.getParameterValues(name + "[]") != null || values != null && values.length != 1)
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        return values == null ? null : values[0];
    }
}
