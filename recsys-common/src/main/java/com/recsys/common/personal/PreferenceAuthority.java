package com.recsys.common.personal;

import java.util.Optional;
import java.util.UUID;

/** 用户域唯一偏好权威。进程内和 gRPC 使用相同的授权、失败和幂等语义。 */
public interface PreferenceAuthority {
    /** 每次读取都核对当前身份、审批和有效期。 */
    Preferences.Snapshot read(PersonalIdentity person);
    /** 由交付服务确认物品与类目后调用，版本冲突不可隐式覆盖。 */
    Preferences.Receipt change(PersonalIdentity person,Preferences.Change change);
    /** 读取本人的原始操作结果。不存在与未授权是不同结果。 */
    Optional<Preferences.Receipt> find(PersonalIdentity person,UUID commandId);
}
