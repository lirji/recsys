package com.recsys.advertiser.pilot;

import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.common.ad.pilot.PilotFinance.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.security.*;

import static com.recsys.platform.web.PersonalRequests.*;

/** 按范围、角色和广告主实时重验，界面允许动作只作提示。 */
public final class PilotAccess {
    private final AdvertiserAuthz authz;
    private final String scope;

    /** 使用项目现有强制权限客户端，拒绝默认服务凭据。 */
    public PilotAccess(AuthProperties auth,AdvertiserAuthz authz,String scope) {
        PersonalAccess.requireSecure(auth);
        ResourceAccess.objectId(scope,"pilot");
        this.authz=authz;
        this.scope=scope;
    }

    /** 每次调用都向授权域核实当前关系。 */
    public boolean allowed(long owner,String permission,boolean write) {
        input(owner>0);
        return authz.pilotAllowed(scope,owner,permission,write);
    }

    /** 主体摘要不含角色，避免同一人切换角色绕过分权。 */
    public String require(long owner,String permission,boolean write) {
        if(!allowed(owner,permission,write)) throw denied();
        return PersonalIdentity.reference("ad-operator",scope,authz.strictCatalogActor());
    }

    /** 受信角色从动作推导，不接受请求正文自选。 */
    public Operator operator(long owner,Role role) {
        String code=switch(role) {
            case READER -> "finance_read";
            case MAKER -> "finance_make";
            case REVIEWER -> "finance_review";
        };
        return new Operator(require(owner,code,role!=Role.READER),role);
    }
}
