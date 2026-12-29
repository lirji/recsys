package com.recsys.platform.security;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class PersonalAccessTest {
    private final PersonalIdentity alice=PersonalIdentity.fromClaims("test","issuer","org","alice","client",null);
    private final AuthProperties security=new AuthProperties();
    private final PersonalAccess access;

    PersonalAccessTest() {
        security.setInternalSecret(UUID.randomUUID().toString());
        access=new PersonalAccess(security,"test");
    }
    @AfterEach void clear(){SecurityContextHolder.clearContext();}

    @Test void personalAndLegacyCannotExchangeProofs() throws Exception {
        assertThat(invoke("/api/me/preferences",alice.scene(),"PERSONAL")).isEqualTo(alice);
        for (String scene:new String[]{"internal","edge",alice.scene().replace("test","other")}) {
            assertThatThrownBy(()->invoke("/api/me/preferences",scene,"PERSONAL")).isInstanceOf(PublicHttpException.class);
        }
        assertThatThrownBy(()->invoke("/api/me/preferences",alice.scene(),"ADMIN")).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->invoke("/api/console/jobs",alice.scene(),"PERSONAL")).isInstanceOf(PublicHttpException.class);
        security.setEnabled(false);
        assertThatThrownBy(()->invoke("/api/me/preferences",alice.scene(),"PERSONAL")).isInstanceOf(PublicHttpException.class);
    }

    private PersonalIdentity invoke(String path,String scene,String role) throws Exception {
        clear();
        var request=new MockHttpServletRequest("GET",path);
        request.addHeader(security.getInternalHeader(),InternalToken.mint(alice.subject(),role,scene,10,
                Instant.now().getEpochSecond(),security.getInternalSecret()));
        var result=new AtomicReference<PersonalIdentity>();
        new InternalTokenAuthFilter(security).doFilter(request,new MockHttpServletResponse(),(req,res)->result.set(access.current()));
        return result.get();
    }
}
