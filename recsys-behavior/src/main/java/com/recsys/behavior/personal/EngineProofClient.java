package com.recsys.behavior.personal;

import com.recsys.common.personal.PersonalProof;
import com.recsys.common.personal.PersonalSession.*;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.web.PersonalServiceHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.net.URI;
import static com.recsys.platform.web.PersonalRequests.*;

/** 回查目的地固定在服务配置内，拒绝错配、服务降级及复用历史授权。 */
@Component
@ConditionalOnProperty(name="recsys.personal.enabled",havingValue="true")
public final class EngineProofClient implements PersonalVerifier,SessionVerifier {
    private final PersonalServiceHttp client;
    public EngineProofClient(AuthProperties auth,@Value("${recsys.personal.engine-url}") URI endpoint) {
        client=new PersonalServiceHttp(auth,endpoint,PersonalServiceHttp.Channel.PROOF);
    }

    /** 核验身份、原曝光和回执引用。 */
    @Override public PersonalProof verify(PersonalProof.Request request) {
        var proof=client.post("verify",request,PersonalProof.class);
        if(!request.person().equals(proof.person()) || !request.exposureId().equals(proof.exposureId())
                || !request.receiptRef().equals(proof.receiptRef())) throw unavailable();
        return proof;
    }

    /** 只接受与原请求完全一致的授权或目标。 */
    @Override public Permit permit(Target target) {
        var reply=client.post("session-permit",target,Permit.class);
        if(!target.equals(reply.target())) throw unavailable();
        return reply;
    }
}
