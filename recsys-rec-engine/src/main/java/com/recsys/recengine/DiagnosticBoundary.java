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
        if (isolated && (RecommendController.class.isAssignableFrom(type)
                || SearchAdsController.class.isAssignableFrom(type)))
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        if (request.getRequestURI().startsWith("/api/debug/")) response.setHeader("Cache-Control", "no-store");
        return true;
    }
}
