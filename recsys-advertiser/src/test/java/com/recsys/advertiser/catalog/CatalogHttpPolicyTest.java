package com.recsys.advertiser.catalog;

import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.protocol.Consistency;
import com.recsys.advertiser.*;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static com.recsys.advertiser.catalog.CatalogWriteRouter.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 四个真实 Controller 同时验证旧路径不吞命令头以及严格模式不接受无头请求。 */
@SuppressWarnings("unchecked")
class CatalogHttpPolicyTest {
    private static final String ROOT = "/api/advertiser";
    private static final String ID = UUID.randomUUID().toString();
    private final AdvertiserService service = mock(AdvertiserService.class);
    private final ObjectProvider<CatalogRuntimeBinding> bindings = mock(ObjectProvider.class);
    private final AdvertiserAuthz authz = mock(AdvertiserAuthz.class);

    @AfterEach void cleanup() {
        SecurityContextHolder.clearContext();
    }

    private CatalogHttpPolicy policy(boolean strict, boolean reliable) {
        AuthProperties security = new AuthProperties();
        security.setInternalSecret(UUID.randomUUID().toString());
        var properties = new CatalogProperties(reliable, reliable, false, false, false, null, null, null);
        return new CatalogHttpPolicy(properties, bindings, authz, security, mock(ResourceAccess.class), strict);
    }

    private MockMvc mvc(CatalogHttpPolicy policy) {
        return MockMvcBuilders.standaloneSetup(new AdvertiserController(service), new AdController(service),
                        new BidwordController(service), new CreativeController(service))
                .addInterceptors(policy).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void rejectAllFourteenBeforeLegacyService() throws Exception {
        var legacy = mvc(policy(false,false));
        var strict = mvc(policy(true,true));
        mvc(policy(false,true)).perform(post(ROOT).header(COMMAND_HEADER,ID)).andExpect(status().isServiceUnavailable());
        for (String route : List.of("POST", "PUT/1", "POST/1/ad", "PUT/ad/2", "PUT/ad/2/status",
                "POST/ad/2/review", "POST/ad/2/submit-review", "DELETE/ad/2", "POST/ad/2/creative",
                "PUT/creative/3", "DELETE/creative/3", "POST/ad/2/bidword", "PUT/bidword/4", "DELETE/bidword/4")) {
            String[] parts = route.split("/",2);
            String path = parts.length == 1 ? ROOT : ROOT + "/" + parts[1];
            HttpMethod method = HttpMethod.valueOf(parts[0]);
            var marked = request(method, path).header(COMMAND_HEADER,ID);
            if (!ROOT.equals(path)) marked.header(OWNER_HEADER, "1");
            legacy.perform(request(method,path)).andExpect(status().isServiceUnavailable());
            legacy.perform(marked).andExpect(status().isServiceUnavailable());
            strict.perform(request(method,path)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service,bindings);
    }

    @Test void rejectRepeatedMalformedOrMisplacedHeaders() throws Exception {
        var strict = mvc(policy(true,true));
        strict.perform(post(ROOT).header(COMMAND_HEADER, ID, ID)).andExpect(status().isBadRequest());
        strict.perform(post(ROOT).header(COMMAND_HEADER,"1-1-1-1-1")).andExpect(status().isBadRequest());
        strict.perform(post(ROOT).header(COMMAND_HEADER,ID).header(OWNER_HEADER,"1")).andExpect(status().isBadRequest());
        for (var bad : List.of("0", "01", "-1", "9223372036854775808", "1,2")) {
            strict.perform(put(ROOT+"/1").header(COMMAND_HEADER,ID).header(OWNER_HEADER,bad)).andExpect(status().isBadRequest());
        }
        strict.perform(put(ROOT+"/1").header(COMMAND_HEADER,ID).header(OWNER_HEADER,"2")).andExpect(status().isBadRequest());
        strict.perform(post(ROOT+"/1/ad").header(COMMAND_HEADER,ID).header(OWNER_HEADER,"2")).andExpect(status().isBadRequest());
        strict.perform(post(ROOT).header(COMMAND_HEADER,ID).param("extra","1")).andExpect(status().isBadRequest());
        strict.perform(get(ROOT).header(COMMAND_HEADER,ID)).andExpect(status().isBadRequest());
        verifyNoInteractions(service,bindings);
    }

    @Test void successfulPreflightCannotAuthorizeAfterShardFailure() throws Exception {
        var strict = policy(true,true);
        when(authz.allowsPlatform("administrate")).thenReturn(true);
        var binding = mock(CatalogRuntimeBinding.class);
        when(bindings.getObject()).thenReturn(binding);
        assertThat(strict.capabilities()).isEqualTo(new CatalogHttpPolicy.Capabilities(true,true,true));
        when(binding.verify(true)).thenThrow(CatalogProtocol.failure(CatalogProtocol.Failure.NOT_READY));
        mvc(strict).perform(post(ROOT).header(COMMAND_HEADER,ID)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(service);
    }

    @Test void strictLookupRejectsShadowAndOverlargeOrMalformedOwnership() {
        var auth = new UsernamePasswordAuthenticationToken("a",null, AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
        auth.setDetails("edge");
        SecurityContextHolder.getContext().setAuthentication(auth);
        ObjectProvider<AuthzEngine> provider = mock(ObjectProvider.class);
        var engine = mock(AuthzEngine.class);
        when(provider.getIfAvailable()).thenReturn(engine);
        var checked = new AdvertiserAuthz("enforce",provider);
        assertThatThrownBy(() -> new AdvertiserAuthz("shadow",provider).catalogOwners(2)).isInstanceOf(ResponseStatusException.class);
        when(engine.lookupResources(any(),eq("view"),eq("advertiser"),eq(Consistency.fullyConsistent())))
                .thenReturn(List.of("2","1"),List.of("0"),List.of("1","2","3"));
        assertThat(checked.catalogOwners(2)).containsExactly(1L,2L);
        assertThatThrownBy(() -> checked.catalogOwners(2)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> checked.catalogOwners(2)).isInstanceOf(ResponseStatusException.class);
        auth.setDetails("service");
        assertThatThrownBy(checked::strictCatalogActor).isInstanceOf(ResponseStatusException.class);
    }
}
