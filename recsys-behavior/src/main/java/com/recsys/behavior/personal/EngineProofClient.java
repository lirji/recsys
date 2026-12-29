package com.recsys.behavior.personal;

import com.recsys.common.personal.PersonalProof;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.security.PersonalAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import static com.recsys.platform.web.PersonalRequests.*;

/** 回查目的地固定在服务配置内。禁止重定向、终端令牌转发和依赖失败时复用上次授权。 */
@Component
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class EngineProofClient implements PersonalVerifier {
    private final RestClient client;
    private final AuthProperties security;

    public EngineProofClient(AuthProperties auth,@Value("${recsys.personal.engine-url}") URI endpoint) {
        PersonalAccess.requireSecure(auth);
        if(endpoint.getHost()==null || endpoint.getUserInfo()!=null || endpoint.getFragment()!=null
                || endpoint.getQuery()!=null || !"".equals(endpoint.getRawPath())
                || !("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())
                     && Set.of("localhost","127.0.0.1","rec-engine","recsys-rec-engine").contains(endpoint.getHost()))) {
            throw new IllegalArgumentException("内部核验服务地址无效");
        }
        this.security=auth;
        var transport=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory=new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.client=RestClient.builder().baseUrl(endpoint.toString()).requestFactory(factory).build();
    }

    /** 只认成功的完整权威响应，其他服务的错误正文不能回传给浏览器。 */
    @Override public PersonalProof verify(PersonalProof.Request request) {
        String token=InternalToken.mint("recsys-behavior","SERVICE","internal",Math.min(10,security.getTokenTtlSeconds()),
                Instant.now().getEpochSecond(),security.getInternalSecret());
        try {
            var response=client.post().uri("/internal/personal/verify")
                    .header(security.getInternalHeader(),token).contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve().toEntity(PersonalProof.class);
            var proof=response.getBody();
            if(response.getStatusCode().value()!=200 || proof==null || !request.person().equals(proof.person())
                    || !request.exposureId().equals(proof.exposureId()) || !request.receiptRef().equals(proof.receiptRef())) {
                throw unavailable();
            }
            return proof;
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
