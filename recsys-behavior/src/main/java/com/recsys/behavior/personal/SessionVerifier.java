package com.recsys.behavior.personal;

import com.recsys.common.personal.PersonalSession.*;

/** 行为域不得按用户号自行推断会话授权和交付内容。 */
@FunctionalInterface
public interface SessionVerifier {
    /** 按当前身份及可选的原交付目标获取短时受理依据。 */
    Permit permit(Target target);
}
