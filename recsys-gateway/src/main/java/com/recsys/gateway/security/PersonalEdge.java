package com.recsys.gateway.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.security.PersonalAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** 明确登记的 Casdoor 客户端才能进入本人通道。重签后下游看不到原用户名、管理员权限或终端令牌。 */
@Component
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
final class PersonalEdge {
    private final AuthProperties security;
    private final EdgeCasdoorProperties oidc;
    private final String client;
    private final String scope;

    PersonalEdge(AuthProperties security, EdgeCasdoorProperties oidc,
                 @Value("${recsys.integration.scope:}") String scope, @Value("${recsys.personal.client-id:}") String client) {
        PersonalAccess.requireSecure(security);
        if(!oidc.isEnabled() || oidc.getIssuer()==null || oidc.getIssuer().isBlank()
                || oidc.getOrganization()==null || oidc.getOrganization().isBlank() || client.isBlank()
                || !scope.matches("[A-Za-z0-9_-]{1,48}") || oidc.getAudiences()==null
                || !GatewaySecurityConfig.audienceOk(java.util.List.of(client),oidc.getOrganization(),oidc.getAudiences())) {
            throw new IllegalStateException("本人通道需要固定的组织、签发方、范围和受权客户端");
        }
        this.security=security;
        this.oidc=oidc;
        this.client=client;
        this.scope=scope;
    }

    /** 进一步限制已由资源服务器校验的 JWT。多受众时必须明确受权方，不能将其他应用的令牌直接换用。 */
    String issue(Authentication auth,Instant now) {
        if(!(auth instanceof JwtAuthenticationToken bearer) || !auth.isAuthenticated()) throw denied();
        var jwt=bearer.getToken();
        String organization=oidc.getOrganization();
        var claims=jwt.getClaims();
        if(!oidc.getIssuer().equals(jwt.getClaimAsString("iss")) || !organization.equals(claims.get("owner"))
                || jwt.getAudience()==null || !jwt.getAudience().contains(client)
                || !"access-token".equals(claims.get("tokenType")) || !"normal-user".equals(claims.get("type"))
                || !authorizedParty(claims,jwt.getAudience().size(),organization)
                || !(claims.get("sub") instanceof String sub) || !sub.equals(auth.getName())
                || jwt.getExpiresAt()==null || !jwt.getExpiresAt().isAfter(now)
                || claims.containsKey("sid") && !(claims.get("sid") instanceof String)) throw denied();
        PersonalIdentity person;
        try {
            person=PersonalIdentity.fromClaims(scope,oidc.getIssuer(),organization,sub,client,(String)claims.get("sid"));
        } catch(IllegalArgumentException invalid) { throw denied(); }
        long ttl=Math.min(Math.min(30,security.getTokenTtlSeconds()),jwt.getExpiresAt().getEpochSecond()-now.getEpochSecond());
        if(ttl<=0) throw denied();
        return InternalToken.mint(person.subject(),PersonalIdentity.ROLE,person.scene(),ttl,now.getEpochSecond(),
                security.getInternalSecret());
    }

    /** Casdoor 共享应用的 azp 是基础 ID。只接受单一且精确的组织派生受众，不能用家族匹配其他客户端。 */
    private boolean authorizedParty(java.util.Map<String,Object> claims,int audiences,String organization) {
        if(!claims.containsKey("azp")) return audiences==1;
        if(!(claims.get("azp") instanceof String party) || party.isBlank()) return false;
        if(client.equals(party)) return true;
        return audiences==1 && client.equals(party+"-org-"+organization);
    }

    private static PublicErrorException denied() { return new PublicErrorException(ErrorCode.FORBIDDEN); }
}
