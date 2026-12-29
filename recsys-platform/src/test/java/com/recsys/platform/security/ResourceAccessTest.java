package com.recsys.platform.security;

import com.lrj.authz.protocol.*;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 覆盖直连、撤权、授权服务不可用和关闭认证时的失败路径。 */
class ResourceAccessTest {
    @AfterEach void reset() { SecurityContextHolder.clearContext(); }

    @Test void scopeAndRevocation() {
        var engine=mock(AuthzEngine.class);
        var beans=new DefaultListableBeanFactory();
        beans.registerSingleton("engine",engine);
        var props=new AuthProperties();
        props.setInternalSecret("test-only-explicit-internal-secret");
        var access=new ResourceAccess(props,beans.getBeanProvider(AuthzEngine.class),"pilot");
        var auth=new UsernamePasswordAuthenticationToken("alice",null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        Runnable read=()->access.require("experiment","current","view");
        denied(403,read);
        verifyNoInteractions(engine);
        auth.setDetails("edge");
        when(engine.check(SubjectRef.user("alice"),"view",ResourceRef.of("experiment","v1/pilot/Y3VycmVudA"),
                Consistency.fullyConsistent())).thenReturn(true,false).thenThrow(new IllegalStateException());
        read.run();
        denied(403,read);
        denied(503,read);
        props.setEnabled(false);
        denied(401,read);
    }

    @Test void safeResourceIds() {
        assertEquals("v1/pilot/dGVzdDE",ResourceAccess.objectId("pilot","test1"));
        for (String id : new String[]{"ab-report-a.csv","engine/a","service:gateway","a+b","a_b"}) {
            String encoded=ResourceAccess.objectId("pilot",id);
            assertTrue(encoded.matches("v1/pilot/[A-Za-z0-9_-]+"));
            assertNotEquals(encoded,ResourceAccess.objectId("other",id));
        }
        denied(400,()->ResourceAccess.objectId("pilot/a","id"));
        denied(400,()->ResourceAccess.objectId("pilot","x".repeat(1024)));
    }

    private static void denied(int code,Runnable run) {
        assertEquals(code,assertThrows(PublicHttpException.class,run::run).getStatusCode().value());
    }
}
