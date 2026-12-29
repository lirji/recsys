package com.recsys.platform.web;

import com.recsys.platform.security.AuthProperties;
import java.net.URI;

/** 保留本人服务的专属接口，调用方不能选择旧曝光通道。 */
public final class PersonalServiceHttp {
    public enum Channel { PROOF, SESSION }
    private final InternalServiceHttp internal;

    public PersonalServiceHttp(AuthProperties auth,URI endpoint,Channel channel) {
        this.internal=new InternalServiceHttp(auth,endpoint,InternalServiceHttp.Channel.valueOf(channel.name()));
    }

    /** 由统一内部调用校验角色、路径和响应。 */
    public <T> T post(String operation,Object request,Class<T> result) {
        return internal.post(operation,request,result);
    }
}
