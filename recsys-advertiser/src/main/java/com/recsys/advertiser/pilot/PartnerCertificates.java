package com.recsys.advertiser.pilot;

import com.recsys.common.ad.pilot.PilotConversions.Client;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.*;

import static com.recsys.platform.web.PersonalRequests.denied;

/** 证书由 Servlet 容器验证。应用再次核对叶证书和获准的唯一来源，不读取任何转发身份头。 */
@ConfigurationProperties("recsys.ad.pilot.partners")
public record PartnerCertificates(List<Client> clients) {
    public PartnerCertificates {
        clients=clients==null?List.of():List.copyOf(clients);
        Set<String> fingerprints=new HashSet<>(),sources=new HashSet<>();
        if(clients.isEmpty() || clients.size()>100) throw new IllegalArgumentException("请配置受信的来源证书");
        for(var c:clients) {
            if(c.source()==null || !c.source().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
                    || c.organization()==null || !c.organization().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
                    || c.advertiserId()<=0 || c.certificateSha()==null || !c.certificateSha().matches("[a-f0-9]{64}")
                    || !fingerprints.add(c.certificateSha()) || !sources.add(c.source()))
                throw new IllegalArgumentException("回传来源和证书必须唯一绑定");
        }
    }

    /** 不接受仅有网关令牌、来源头或客户端转发证书的请求。 */
    public Client resolve(HttpServletRequest request) {
        if(!request.isSecure() || request.getHeader("X-Forwarded-Client-Cert")!=null
                || request.getHeader("X-Internal-Auth")!=null || request.getHeader("Authorization")!=null) throw denied();
        Object value=request.getAttribute("jakarta.servlet.request.X509Certificate");
        if(!(value instanceof X509Certificate[] chain) || chain.length==0 || chain[0]==null) throw denied();
        String hash;
        try {
            chain[0].checkValidity();
            hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
        } catch(java.security.GeneralSecurityException invalid) {throw denied();}
        return clients.stream().filter(c->hash.equals(c.certificateSha())).findFirst().orElseThrow(
                com.recsys.platform.web.PersonalRequests::denied);
    }
}
