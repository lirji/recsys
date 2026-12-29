package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalSession;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.web.PersonalServiceHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.net.URI;

/** 仅显式启用会话时建立行为域连接，不共享用户的浏览器凭据。 */
@Component
@ConditionalOnProperty(name={"recsys.personal.enabled","recsys.personal.sessions-enabled"},havingValue="true")
public final class SessionInterestClient {
    private final PersonalServiceHttp client;
    public SessionInterestClient(AuthProperties auth,@Value("${recsys.personal.behavior-url}") URI endpoint) {
        client=new PersonalServiceHttp(auth,endpoint,PersonalServiceHttp.Channel.SESSION);
    }
    /** 读取服务端最新代次和实际可用状态。 */
    public PersonalSession.Context read(PersonalSession.Owner owner) {
        return client.post("session-context",owner,PersonalSession.Context.class);
    }
}
