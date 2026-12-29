package com.recsys.behavior.personal;

import com.recsys.common.personal.PersonalProof;

/** 内部核验端口，不接受终端自行构造的资格内容。 */
@FunctionalInterface
public interface PersonalVerifier {
    /** 按原资格、曝光号和本人引用重新核验。 */
    PersonalProof verify(PersonalProof.Request request);
}
