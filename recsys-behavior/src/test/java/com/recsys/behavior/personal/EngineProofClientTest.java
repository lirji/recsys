package com.recsys.behavior.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.exposure.NaturalQualification.Policy;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalProof;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.web.PublicHttpException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** 回环 HTTP 原样核验服务身份、三元资格绑定及重定向拒绝。 */
class EngineProofClientTest {
    @Test void explicitServiceOnlyAndNoRedirectOrCrossOwnerFallback() throws Exception {
        var auth=new AuthProperties();
        var endpoint=URI.create("http://127.0.0.1");
        assertThrows(IllegalStateException.class,()->new EngineProofClient(auth,endpoint));
        auth.setInternalSecret(randomUUID().toString());
        for(String uri:new String[]{"http://invalid","https://user@localhost","https://localhost/override","https://localhost?v=1"}) {
            assertThrows(IllegalArgumentException.class,()->new EngineProofClient(auth,URI.create(uri)));
        }
        var p=PersonalIdentity.fromClaims("test","issuer","org","subject","app","sid");
        var proof=new PersonalProof(p,randomUUID(),randomUUID(),randomUUID(),randomUUID(),7,42,2,"Film",
                "FEED","test:rule","exp-v1","RULE","RULE","OK",null,"ISOLATED",
                new Policy("natural-text-v1",5000,1000,300000),2000,302000,true,null,false);
        var request=new PersonalProof.Request(p,proof.exposureId(),proof.receiptRef());
        var json=new ObjectMapper();
        var captured=new AtomicReference<InternalToken.Claims>();
        var status=new AtomicInteger(200);
        var redirects=new AtomicInteger();
        var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/internal/personal/verify",exchange->{
            try(exchange) {
                captured.set(InternalToken.verify(exchange.getRequestHeaders().getFirst(auth.getInternalHeader()),
                        Instant.now().getEpochSecond(),auth.getInternalSecret()));
                var body=json.readValue(exchange.getRequestBody(),PersonalProof.Request.class);
                byte[] output=json.writeValueAsBytes(proof);
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.getResponseHeaders().add("Location","/wrong");
                exchange.sendResponseHeaders(request.equals(body)?status.get():200,output.length);
                exchange.getResponseBody().write(output);
            }
        });
        http.createContext("/wrong",e->{redirects.incrementAndGet();e.close();});
        http.start();
        try {
            var client=new EngineProofClient(auth,URI.create("http://127.0.0.1:"+http.getAddress().getPort()));
            assertEquals(proof,client.verify(request));
            assertEquals("SERVICE",captured.get().roles());
            assertEquals("recsys-behavior",captured.get().subject());
            assertTrue(captured.get().exp()<=Instant.now().getEpochSecond()+10);
            for(int code:new int[]{403,404,409,307,500,202}) {
                status.set(code);
                var error=assertThrows(PublicHttpException.class,()->client.verify(request));
                assertEquals(code>=400 && code<500?code:503,error.getStatusCode().value());
            }
            assertThrows(PublicHttpException.class,()->client.verify(new PersonalProof.Request(p,randomUUID(),proof.receiptRef())));
            assertEquals(0,redirects.get());
        } finally { http.stop(0); }
    }
}
