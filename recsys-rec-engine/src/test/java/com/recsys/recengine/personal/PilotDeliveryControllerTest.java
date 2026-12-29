package com.recsys.recengine.personal;

import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.personal.*;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实 MVC 绑定与自然上下文复核。浏览器永远不能指定广告、账务、用户或自然列表。 */
class PilotDeliveryControllerTest {
    @Test void remoteOwnerOnlyExistsForCompleteConfiguration() {
        for(boolean remote:List.of(false,true)) for(boolean edge:List.of(false,true)) for(boolean personal:List.of(false,true)) {
            try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                var auth=new com.recsys.platform.security.AuthProperties();
                auth.setInternalSecret(UUID.randomUUID().toString());
                auth.setServiceName("recsys-rec-engine");
                context.registerBean(com.recsys.platform.security.AuthProperties.class,()->auth);
                org.springframework.test.context.support.TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                        "recsys.integration.scope=pilot", "recsys.ad.pilot.edge="+edge,"recsys.personal.enabled="+personal,
                        "recsys.ad.serving.mode="+(remote?"grpc":"in-process"));
                context.register(RemotePilotConfiguration.class);
                context.refresh();
                org.junit.jupiter.api.Assertions.assertEquals(remote && edge && personal?1:0,
                        context.getBeanNamesForType(Owner.class).length);
            }
        }
    }

    @Test void trustedItemsOnlyAndRevocationPreservesRelease() throws Exception {
        var user=new PersonalIdentity("isolated","a".repeat(64),"b".repeat(64),"-");
        var session=mock(PersonalAccess.class);
        var natural=mock(VerifiedNaturalDeliveryService.class);
        var preferences=mock(PreferenceAuthority.class);
        var owner=mock(Owner.class);
        var mvc=MockMvcBuilders.standaloneSetup(new PilotDeliveryController(owner,session,natural,preferences))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(session.current()).thenReturn(user);
        var id=UUID.randomUUID();
        var ref=UUID.randomUUID();
        var q=UUID.randomUUID();
        String path="/api/delivery/v1/operations/"+id;
        String body="""
                {"placement":"test","scene":"FEED","size":2,"contextRef":"%s"}
                """.formatted(ref);
        for(String extra:List.of("userId","adId","price","owner","items","size"))
            mvc.perform(put(path).contentType("application/json").content(body.replace("{","{\""+extra+"\":7,")))
                    .andExpect(status().isBadRequest());
        verifyNoInteractions(natural,owner);
        long expires=System.currentTimeMillis()+100000;
        var visible=new PersonalViews.Item("91",1,"title","category","description",null,null,null);
        when(natural.placementContext(user,ref)).thenReturn(new PersonalViews.View(ref.toString(),null,"COMPLETE",
                "v1",5000,1000,0L,expires,true,false,null,List.of(visible)));
        var view=new Delivery(id,ref,Status.HELD,List.of(new Slot(1,"91",false,null),new Slot(2,"42",true,"ad")),
                q,0L,expires,false,5000,1000);
        when(owner.issue(user,id,new Request("test","FEED",2,ref),new Context(List.of(91L),expires))).thenReturn(view);
        mvc.perform(put(path).contentType("application/json").content(body)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.slots[1].sponsored").value(true));
        var stale=new Delivery(id,ref,Status.ORGANIC,List.of(new Slot(1,"93",false,null)),null,null,null,false,null,null);
        when(owner.operation(user,id)).thenReturn(stale);
        mvc.perform(get(path)).andExpect(status().isForbidden());
        when(preferences.read(user)).thenReturn(new Preferences.Snapshot(7,1,true,false,false,List.of()));
        String receipt="/api/delivery/v1/receipts/"+id;
        String proof="{\"qualificationRef\":\""+q+"\",\"position\":2,\"kind\":\"CLICK\"}";
        mvc.perform(put(receipt).contentType("application/json").content(proof)).andExpect(status().isForbidden());
        mvc.perform(put(receipt).contentType("application/json").content(proof.replace("{","{\"hidden\":false,")))
                .andExpect(status().isBadRequest());
        verify(owner,never()).receive(any(),any(),any());
        var release=new ReceiptRequest(q,Kind.RELEASE,2,0,0,false);
        when(owner.receive(user,id,release)).thenReturn(new Receipt(id,q,Kind.RELEASE,true,Status.RELEASED,null,1));
        mvc.perform(put(receipt).contentType("application/json").content(proof.replace("CLICK","RELEASE")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RELEASED"));
        verify(owner).receive(user,id,release);
    }
}
