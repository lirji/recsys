package com.recsys.platform.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** 本人流量与管理面、旧自然曝光和内部服务严格分开。每次读写和回查均重新解析。 */
@Component
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class PersonalAccess {
    private final AuthProperties auth;
    private final String scope;

    public PersonalAccess(AuthProperties auth,@Value("${recsys.integration.scope:}") String scope) {
        this.auth=auth;
        this.scope=scope;
        requireSecure(auth);
        if(!scope.matches("[A-Za-z0-9_-]{1,48}")) throw new IllegalStateException("未指定本人试点范围");
    }

    /** 禁止默认密钥、未启用安全或无期限的服务身份用于本人业务。 */
    public static void requireSecure(AuthProperties auth) {
        if(!auth.isEnabled() || auth.getInternalSecret()==null || auth.getInternalSecret().isBlank()
                || auth.getInternalSecret().equals(new AuthProperties().getInternalSecret())
                || auth.getTokenTtlSeconds()<1) throw new IllegalStateException("请启用独立的身份凭据");
    }

    /** 登录身份仍需经过用户域绑定、来源、有效期和授权范围核对。 */
    public PersonalIdentity current() {
        var identity=SecurityContextHolder.getContext().getAuthentication();
        if(!auth.isEnabled() || identity==null || !identity.isAuthenticated()) {
            throw new PublicHttpException(ErrorCode.UNAUTHENTICATED);
        }
        if(identity.getAuthorities().size()!=1 || !identity.getAuthorities().iterator().next().getAuthority()
                .equals("ROLE_"+PersonalIdentity.ROLE) || !(identity.getDetails() instanceof String scene)) throw denied();
        try { return PersonalIdentity.parse(scope,identity.getName(),scene); }
        catch(IllegalArgumentException invalid) { throw denied(); }
    }

    /** 回查仅接受指定内部服务身份。旧 edge 和本人令牌都不能充当服务。 */
    public void service(String caller,PersonalIdentity acting) {
        requireService(auth,caller);
        if(acting==null || !scope.equals(acting.scope())) throw denied();
    }

    /** 验证单一服务身份。网关转发、个人身份与匿名请求均不可用。 */
    public static void requireService(AuthProperties auth,String caller) {
        var a=SecurityContextHolder.getContext().getAuthentication();
        if(!auth.isEnabled() || a==null || !a.isAuthenticated() || !"internal".equals(a.getDetails())
                || !caller.equals(a.getName()) || a.getAuthorities().size()!=1
                || !"ROLE_SERVICE".equals(a.getAuthorities().iterator().next().getAuthority())) throw denied();
    }

    private static PublicHttpException denied() { return new PublicHttpException(ErrorCode.FORBIDDEN); }
}
