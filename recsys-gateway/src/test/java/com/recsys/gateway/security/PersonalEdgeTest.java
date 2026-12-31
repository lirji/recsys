package com.recsys.gateway.security;

import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class PersonalEdgeTest {
    final AuthProperties security=new AuthProperties();
    final EdgeCasdoorProperties oidc=new EdgeCasdoorProperties();
    final Instant now=Instant.now();
    final String issuer="https://id.example.test";
    final String client="pilot";
    final String scope="movies-test";
    final String sub=UUID.randomUUID().toString();

    PersonalEdgeTest() {
        security.setInternalSecret(UUID.randomUUID().toString());
        oidc.setEnabled(true);
        oidc.setIssuer(issuer);
        oidc.setAudiences(List.of(client));
    }

    private JwtAuthenticationToken auth(Map<String,Object> extra) {
        var jwt=Jwt.withTokenValue("test").header("alg","RS256").issuer(issuer).subject(sub)
                .claim("owner","recsys").claim("tokenType","access-token").claim("type","normal-user")
                .audience(List.of(client)).expiresAt(now.plusSeconds(18))
                .claims(c->c.putAll(extra)).build();
        return new JwtAuthenticationToken(jwt,List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    @Test void deliveryUsesTheSamePersonalIdentityWithoutAdministrativeRoles() {
        var filter=new IdentityPropagationFilter(security,new PersonalEdge(security,oidc,scope,client));
        for(String path:List.of("/api/delivery/v1/operations/","/api/delivery/v1/receipts/")) {
            var incoming=MockServerWebExchange.from(MockServerHttpRequest.put(path+UUID.randomUUID())
                    .header(security.getInternalHeader(),"untrusted"));
            var sent=new AtomicReference<ServerWebExchange>();
            filter.filter(incoming,e->{sent.set(e);return Mono.empty();})
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth(Map.of("sid","a")))).block();
            var proof=InternalToken.verify(sent.get().getRequest().getHeaders().getFirst(security.getInternalHeader()),
                    now.getEpochSecond(),security.getInternalSecret());
            assertThat(proof.roles()).isEqualTo("PERSONAL");
            assertThat(PersonalIdentity.parse(scope,proof.subject(),proof.scene()))
                    .isEqualTo(PersonalIdentity.fromClaims(scope,issuer,"recsys",sub,client,"a"));
        }
        assertThat(PersonalIdentity.ownsPath("/api/delivery/v10/operations")).isFalse();
    }

    @Test void scopedIdentityDoesNotPropagateRawClaimsOrRoles() {
        var edge=new PersonalEdge(security,oidc,scope,client);
        var filter=new IdentityPropagationFilter(security,edge);
        var incoming=MockServerWebExchange.from(MockServerHttpRequest.get("/api/me/preferences")
                .header(HttpHeaders.AUTHORIZATION,"untrusted").header(security.getInternalHeader(),"untrusted"));
        var sent=new AtomicReference<ServerWebExchange>();
        filter.filter(incoming,e->{sent.set(e);return Mono.empty();})
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth(Map.of("sid","a")))).block();
        var headers=sent.get().getRequest().getHeaders();
        assertThat(headers.get(HttpHeaders.AUTHORIZATION)).isNull();
        var proof=InternalToken.verify(headers.getFirst(security.getInternalHeader()),now.getEpochSecond(),security.getInternalSecret());
        assertThat(proof.roles()).isEqualTo("PERSONAL");
        assertThat(proof.exp()).isLessThanOrEqualTo(now.getEpochSecond()+18);
        var p=PersonalIdentity.parse(scope,proof.subject(),proof.scene());
        assertThat(p).isEqualTo(PersonalIdentity.fromClaims(scope,issuer,"recsys",sub,client,"a"));
        var next=PersonalIdentity.fromClaims(scope,issuer,"recsys",sub,client,"b");
        assertThat(p.subject()).isEqualTo(next.subject()).isNotEqualTo(sub);
        assertThat(p.device()).isNotEqualTo(next.device());
        assertThatThrownBy(()->PersonalIdentity.parse("other",proof.subject(),proof.scene())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void sharedApplicationRequiresExactTenantAudienceAndHumanAccessToken() {
        String derived=client+"-org-recsys";
        var edge=new PersonalEdge(security,oidc,scope,derived);
        assertThat(edge.issue(auth(Map.of("aud",List.of(derived),"azp",client)),now)).isNotBlank();
        for(var patch:List.<Map<String,Object>>of(Map.of("azp","other"),Map.of("owner","other"),
                Map.of("tokenType","refresh-token"),Map.of("type","application"),Map.of("aud",List.of(client)),
                Map.of("aud",List.of(derived,"other")),Map.of("aud",List.of(client+"-org-other")))) {
            var claims=new java.util.HashMap<String,Object>();
            claims.put("aud",List.of(derived));
            claims.put("azp",client);
            claims.putAll(patch);
            assertThatThrownBy(()->edge.issue(auth(claims),now)).isInstanceOf(PublicErrorException.class);
        }
    }

    @Test void requiresEveryIdentityDimensionAndExplicitBinding() {
        var edge=new PersonalEdge(security,oidc,scope,client);
        for(var c:List.<Map<String,Object>>of(Map.of("owner","wrong"),Map.of("iss","https://example.org"),
                Map.of("aud",List.of("another")),Map.of("azp","wrong"),Map.of("aud",List.of(client,"untrusted")),
                Map.of("exp",now.minusSeconds(1)),Map.of("sid","a\nb"))) {
            assertThatThrownBy(()->edge.issue(auth(c),now)).isInstanceOf(PublicErrorException.class);
        }
        assertThat(edge.issue(auth(Map.of("aud",List.of(client,"other"),"azp",client)),now)).isNotBlank();
        assertThatThrownBy(()->new PersonalEdge(new AuthProperties(),oidc,scope,client)).isInstanceOf(IllegalStateException.class);
        oidc.setEnabled(false);
        assertThatThrownBy(()->new PersonalEdge(security,oidc,scope,client)).isInstanceOf(IllegalStateException.class);
    }

    @Test void foreignOrganizationsCannotInjectShortGroupRoles() {
        assertThat(GatewaySecurityConfig.rolesFromGroups(
                List.of("other/admins","recsys/other/admins","recsys/advertisers","recsys/admins"),
                oidc.getGroupRoles(),"recsys")).extracting(a->a.getAuthority())
                .containsExactly("ROLE_ADVERTISER","ROLE_ADMIN");
    }

    /** 14 同一签发方、相同用户号和会话号，组织与受众均须与本机配置相符。 */
    @Test void pairedOrganizationsRejectEachOthersSessions() {
        var identities=new java.util.HashSet<String>();
        for(String org:List.of("alpha","beta")) {
            var config=new EdgeCasdoorProperties();
            config.setEnabled(true);
            config.setIssuer(issuer);
            config.setOrganization(org);
            config.setAudiences(List.of(client));
            String tenant=client+"-org-"+org;
            var edge=new PersonalEdge(security,config,scope+"-"+org,tenant);
            for(String owner:List.of("alpha","beta")) {
                for(String audience:List.of(client+"-org-alpha",client+"-org-beta")) {
                    var token=auth(Map.of("owner",owner,"aud",List.of(audience),"azp",client,"sid","same"));
                    if(!org.equals(owner) || !tenant.equals(audience)) {
                        assertThatThrownBy(()->edge.issue(token,now)).isInstanceOf(PublicErrorException.class);
                        continue;
                    }
                    var proof=InternalToken.verify(edge.issue(token,now),now.getEpochSecond(),security.getInternalSecret());
                    var person=PersonalIdentity.parse(scope+"-"+org,proof.subject(),proof.scene());
                    assertThat(person).isEqualTo(PersonalIdentity.fromClaims(scope+"-"+org,issuer,org,sub,tenant,"same"));
                    assertThat(identities.add(person.subject())).isTrue();
                }
            }
        }
        assertThat(identities).hasSize(2);
    }
}
