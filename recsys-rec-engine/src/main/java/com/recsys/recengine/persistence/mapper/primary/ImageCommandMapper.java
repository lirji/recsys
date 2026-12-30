package com.recsys.recengine.persistence.mapper.primary;

import com.recsys.common.personal.PersonalIdentity;
import java.util.*;

/** 在同一部署范围内以数据库为准，设备与主体均须匹配。 */
public interface ImageCommandMapper {
    record Row(UUID ref,String state,String pin,String patternHash,long expiresMs) {}
    boolean lockScope(String scope);
    long now();
    int expire(String scope,long now);
    int purge(String scope,long before);
    List<PersonalIdentity> owners(String scope);
    boolean available(PersonalIdentity p,boolean deleting);
    Row find(PersonalIdentity p,UUID command,UUID ref);
    int insert(PersonalIdentity p,UUID command,Row row);
    int remove(PersonalIdentity p,UUID command);
}
