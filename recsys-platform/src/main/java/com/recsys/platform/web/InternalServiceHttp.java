package com.recsys.platform.web;

import com.recsys.common.behavior.LegacyDelivery;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.security.PersonalAccess;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import static com.recsys.platform.web.PersonalRequests.*;

/** 内部服务之间的专用短凭据通道。固定调用关系、目标与路径，禁止重定向和转发浏览器身份。 */
public final class InternalServiceHttp {
    public enum Channel {
        PROOF("recsys-behavior",Set.of("rec-engine","recsys-rec-engine"),Set.of("verify","session-permit")),
        SESSION("recsys-rec-engine",Set.of("behavior","recsys-behavior"),Set.of("session-context")),
        LEGACY_ACCEPT(LegacyDelivery.ENGINE,Set.of("behavior","recsys-behavior"),Set.of(LegacyDelivery.ACCEPT)),
        LEGACY_LOOKUP(LegacyDelivery.BEHAVIOR,Set.of("rec-engine","recsys-rec-engine"),Set.of(LegacyDelivery.LOOKUP));
        final String caller;
        final Set<String> hosts;
        final Set<String> paths;
        Channel(String caller,Set<String> hosts,Set<String> paths) { this.caller=caller;this.hosts=hosts;this.paths=paths; }
    }
    private final RestClient client;
    private final AuthProperties security;
    private final Channel channel;

    public InternalServiceHttp(AuthProperties auth,URI endpoint,Channel channel) {
        PersonalAccess.requireSecure(auth);
        if(endpoint.getHost()==null || endpoint.getUserInfo()!=null || endpoint.getFragment()!=null
                || endpoint.getQuery()!=null || !"".equals(endpoint.getRawPath())
                || !("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())
                     && (Set.of("localhost","127.0.0.1").contains(endpoint.getHost()) || channel.hosts.contains(endpoint.getHost())))) {
            throw new IllegalArgumentException("内部核验服务地址无效");
        }
        this.security=auth;
        this.channel=channel;
        var transport=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(800)).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory=new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(channel==Channel.SESSION?Duration.ofMillis(800):Duration.ofSeconds(3));
        this.client=RestClient.builder().baseUrl(endpoint.toString()).requestFactory(factory).build();
    }

    /** 只接受完整成功响应，其他服务的错误正文不会回传给浏览器。 */
    public <T> T post(String operation,Object request,Class<T> result) {
        if(!channel.paths.contains(operation)) throw denied();
        String token=InternalToken.mint(channel.caller,"SERVICE","internal",Math.min(10,security.getTokenTtlSeconds()),
                Instant.now().getEpochSecond(),security.getInternalSecret());
        try {
            String base=channel==Channel.LEGACY_ACCEPT || channel==Channel.LEGACY_LOOKUP
                    ? LegacyDelivery.PATH : "/internal/personal/";
            var response=client.post().uri(base+operation)
                    .header(security.getInternalHeader(),token).contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve().toEntity(result);
            if(response.getStatusCode().value()!=200 || response.getBody()==null) throw unavailable();
            return response.getBody();
        } catch(RestClientResponseException error) {
            throw switch(error.getStatusCode().value()) {
                case 403 -> denied();
                case 404 -> missing();
                case 409 -> conflict();
                default -> unavailable();
            };
        } catch(RuntimeException failure) { throw unavailable(); }
    }
}
