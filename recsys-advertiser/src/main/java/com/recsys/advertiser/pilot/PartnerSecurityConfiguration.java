package com.recsys.advertiser.pilot;

import com.recsys.platform.web.PublicHttpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** 独立来源路径不经过普通内部签名过滤器，默认无任何接收入口。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name={"recsys.ad.pilot.admin","recsys.ad.pilot.partners.enabled"},havingValue="true")
@EnableConfigurationProperties(PartnerCertificates.class)
public class PartnerSecurityConfiguration {
    /** 由绑定客户端证书完成身份判定。此路径没有浏览器 Cookie、会话或重定向。 */
    @Bean @Order(1)
    public SecurityFilterChain partnerSecurity(HttpSecurity http,PartnerCertificates peers) throws Exception {
        return http.securityMatcher("/api/partners/v1/**")
                .csrf(csrf->csrf.disable())
                .requestCache(cache->cache.disable())
                .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth->auth.anyRequest().access((ignored,context)->{
                    try {
                        peers.resolve(context.getRequest());
                        return new AuthorizationDecision(true);
                    } catch(PublicHttpException rejected) {return new AuthorizationDecision(false);}
                })).build();
    }
}
