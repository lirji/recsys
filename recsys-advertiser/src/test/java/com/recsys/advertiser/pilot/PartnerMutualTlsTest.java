package com.recsys.advertiser.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.PilotConversions.*;
import com.recsys.platform.security.InternalSecurityConfig;
import com.recsys.platform.web.GlobalExceptionHandler;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import javax.net.ssl.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Ssl;
import org.springframework.boot.web.servlet.*;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.*;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 TLS 连接。信任链有效仍必须匹配配置的来源，客户端身份头不能替代叶证书。 */
class PartnerMutualTlsTest {
    @TempDir Path dir;
    private final String password=UUID.randomUUID().toString();

    @TestConfiguration(proxyBeanMethods=false)
    @EnableWebMvc
    @Import({InternalSecurityConfig.class,PartnerSecurityConfiguration.class,ConversionInboxController.class,
            GlobalExceptionHandler.class})
    static class Web {
        @Bean ObjectMapper json(){return new ObjectMapper();}
        @Bean Inbox inbox(){return mock(Inbox.class);}
        @Bean TomcatServletWebServerFactory server(Environment env) throws Exception {
            var factory=new TomcatServletWebServerFactory(0);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            factory.setBaseDirectory(Path.of(env.getRequiredProperty("fixture.base")).resolve("server").toFile());
            var ssl=new Ssl();
            ssl.setEnabled(true);
            ssl.setKeyStore(env.getRequiredProperty("fixture.key"));
            ssl.setTrustStore(env.getRequiredProperty("fixture.trust"));
            ssl.setKeyStoreType("PKCS12");
            ssl.setTrustStoreType("PKCS12");
            ssl.setKeyStorePassword(env.getRequiredProperty("fixture.password"));
            ssl.setTrustStorePassword(env.getRequiredProperty("fixture.password"));
            ssl.setClientAuth(Ssl.ClientAuth.WANT);
            factory.setSsl(ssl);
            return factory;
        }
        @Bean ServletRegistrationBean<DispatcherServlet> servlet(AnnotationConfigServletWebServerApplicationContext ctx) {
            var servlet=new ServletRegistrationBean<>(new DispatcherServlet(ctx),"/");
            servlet.setName("dispatcherServlet");
            servlet.setLoadOnStartup(1);
            return servlet;
        }
        @Bean FilterRegistrationBean<DelegatingFilterProxy> security() {
            return new FilterRegistrationBean<>(new DelegatingFilterProxy("springSecurityFilterChain"));
        }
    }

    private KeyStore ephemeral(String id) throws Exception {
        Path file=dir.resolve(id+".p12");
        var command=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","keytool").toString(),
                "-genkeypair","-alias",id,"-keyalg","EC","-groupname","secp256r1",
                "-dname","CN="+id,"-validity","1","-ext","SAN=ip:127.0.0.1","-storetype","PKCS12",
                "-keystore",file.toString(),"-storepass:env","LAB_PASSWORD","-noprompt");
        command.environment().put("LAB_PASSWORD",password);
        var proc=command.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(proc.waitFor(15,TimeUnit.SECONDS));
            assertEquals(0,proc.exitValue());
        } finally {
            if(proc.isAlive()) proc.destroyForcibly();
        }
        return KeyStore.getInstance(file.toFile(),password.toCharArray());
    }

    private HttpClient client(KeyStore trust,KeyStore keys) throws Exception {
        var anchors=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        anchors.init(trust);
        var identities=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        if(keys!=null) identities.init(keys,password.toCharArray());
        var ssl=SSLContext.getInstance("TLS");
        ssl.init(keys==null?new KeyManager[0]:identities.getKeyManagers(),anchors.getTrustManagers(),null);
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).sslContext(ssl).build();
    }

    private static HttpResponse<String> send(HttpClient client,String url,String body,String... headers) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8));
        if(body!=null) request.header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofString(body));
        if(headers.length>0) request.headers(headers);
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void acceptsOnlyMappedCertificateAndKeepsInternalRoutesPrivate() throws Exception {
        var server=ephemeral("serving");
        var approved=ephemeral("source");
        var another=ephemeral("unmapped");
        var trust=KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        trust.setCertificateEntry("serving",server.getCertificate("serving"));
        trust.setCertificateEntry("source",approved.getCertificate("source"));
        trust.setCertificateEntry("unmapped",another.getCertificate("unmapped"));
        try(var file=Files.newOutputStream(dir.resolve("trust.p12"))) {trust.store(file,password.toCharArray());}
        var fingerprint=CatalogEventCodec.digest(approved.getCertificate("source").getEncoded());
        var partner=new Client("source","lab",7,fingerprint);
        String features="recsys.ad.pilot.",p=features+"partners.clients[0].";
        Map<String,Object> env=new HashMap<>();
        env.put("fixture.base",dir.toString());
        env.put("fixture.key",dir.resolve("serving.p12").toUri().toString());
        env.put("fixture.trust",dir.resolve("trust.p12").toUri().toString());
        env.put("fixture.password",password);
        env.put("recsys.security.enabled","true");
        env.put("recsys.security.internal-secret",UUID.randomUUID().toString());
        env.put(features+"admin","true");
        env.put(features+"partners.enabled","true");
        env.put(p+"source","source");env.put(p+"organization","lab");
        env.put(p+"advertiser-id","7");env.put(p+"certificate-sha",fingerprint);
        try(var ctx=new AnnotationConfigServletWebServerApplicationContext();
            var anonymous=client(trust,null);var mapped=client(trust,approved);var unknown=client(trust,another)) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("temporary",env));
            ctx.register(Web.class);
            ctx.refresh();
            var api=ctx.getBean(Inbox.class);
            var event=UUID.randomUUID();
            var request=new Request("b".repeat(64),null,"a".repeat(64),"PURCHASE",1746000000000L,"22","CNY",null,null,null);
            var expected=new Receipt(event,"ACCEPTED","PENDING","WAITING",1746000001000L);
            when(api.receive(partner,event,request)).thenReturn(expected);
            when(api.query(partner,event)).thenReturn(expected);
            String base="https://127.0.0.1:"+ctx.getWebServer().getPort();
            String url=base+"/api/partners/v1/conversions/"+event;
            String body=new ObjectMapper().writeValueAsString(request);
            assertEquals(403,send(anonymous,url,body).statusCode());
            assertEquals(403,send(unknown,url,body).statusCode());
            for(String header:List.of("Authorization","X-Internal-Auth","X-Forwarded-Client-Cert"))
                assertEquals(403,send(mapped,url,body,header,"ignored").statusCode());
            assertEquals(401,send(mapped,base+"/api/advertiser/7/operation-access",null).statusCode());
            for(String invalid:List.of(body+"{}",body.replace("\"22\"","22"),
                    body.replace("{","{\"source\":\"other\","),body.replace("{","{\"value\":\"22\",")))
                assertEquals(400,send(mapped,url,invalid).statusCode());
            assertEquals(413,send(mapped,url," ".repeat(4100)).statusCode());
            verifyNoInteractions(api);
            var accepted=send(mapped,url,body);
            assertEquals(202,accepted.statusCode());
            assertTrue(accepted.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            assertEquals("1746000001000",new ObjectMapper().readTree(accepted.body()).path("nextCheckAt").textValue());
            assertEquals(200,send(mapped,url,null).statusCode());
            assertEquals(400,send(mapped,url+"?source=other",null).statusCode());
            verify(api).receive(partner,event,request);
            verify(api).query(partner,event);
            verifyNoMoreInteractions(api);
        }
    }
}
