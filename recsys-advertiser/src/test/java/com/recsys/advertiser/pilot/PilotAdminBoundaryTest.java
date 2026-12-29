package com.recsys.advertiser.pilot;

import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.recsys.proto.pilot.PilotClient;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 页面许可只提供入口。读取、经办和复核在每次命令时都必须复核，跨账户不访问账本。 */
class PilotAdminBoundaryTest {
    @Test void permissionAndAccountAreRecheckedEvenAfterARead() throws Exception {
        var auth=new AuthProperties();
        auth.setInternalSecret(UUID.randomUUID().toString());
        var acl=mock(AdvertiserAuthz.class);
        var access=new PilotAccess(auth,acl,"lab");
        var pilot=mock(PilotClient.class);
        var mvc=MockMvcBuilders.standaloneSetup(new FinanceController(pilot,access),
                        new PilotCapabilitiesController(access,false,false,false,true))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String root="/api/advertiser/7",path=root+"/operation-access";
        when(acl.strictCatalogActor()).thenReturn("operator");
        when(acl.pilotAllowed("lab",7,"finance_make",true)).thenReturn(true);
        mvc.perform(get(path)).andExpect(status().isForbidden());
        when(acl.pilotAllowed("lab",7,"finance_read",false)).thenReturn(true);
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.advertiserId").value("7"))
                .andExpect(jsonPath("$.financeMake").value(true)).andExpect(jsonPath("$.financeReview").value(false))
                .andExpect(jsonPath("$.campaignView").value(false)).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get(path+"?user=operator")).andExpect(status().isBadRequest());
        mvc.perform(get(root+"/finance/accounts/8")).andExpect(status().isForbidden());
        mvc.perform(get(root+"/finance/entries?limit=10&limit=20")).andExpect(status().isBadRequest());
        when(acl.pilotAllowed("lab",7,"finance_make",true)).thenReturn(false);
        var id=UUID.randomUUID();
        String command=root+"/finance/commands/"+id;
        String body="""
            {"action":"TOP_UP","accountId":"7","expectedVersion":"0","amount":"10.00","currency":"CNY","reasonCode":"LAB"}
            """;
        mvc.perform(put(command).contentType("application/json").content(body)).andExpect(status().isForbidden());
        when(acl.pilotAllowed("lab",7,"finance_make",true)).thenReturn(true);
        for(String invalid:new String[]{body.replace("\"7\"","\"8\""),body.replace("\"7\"","9007199254740992"),
                body.replace("{","{\"actor\":\"x\","),body.replace("\"10.00\"","10.00"),body.replace("\"0\"","false")})
            mvc.perform(put(command).contentType("application/json").content(invalid)).andExpect(status().isBadRequest());
        verifyNoInteractions(pilot);
        var actor=access.operator(7,Role.MAKER);
        var req=new Request(Action.TOP_UP,7,"10.00","CNY",null,0,"LAB",null,null);
        var receipt=new Receipt(id,Action.TOP_UP,"10.000000",null,"LAB",0,"a".repeat(64),null,State.REVIEW,1,2,true);
        when(pilot.submit(7,actor,id,req)).thenReturn(receipt);
        mvc.perform(put(command).contentType("application/json").content(body)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.submittedMs").value("1")).andExpect(jsonPath("$.state").value("REVIEW"));
        verify(pilot).submit(7,actor,id,req);
        verifyNoMoreInteractions(pilot);
    }
}
