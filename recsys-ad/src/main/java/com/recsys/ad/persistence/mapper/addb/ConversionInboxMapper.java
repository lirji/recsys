package com.recsys.ad.persistence.mapper.addb;

import com.recsys.ad.persistence.model.ConversionInboxRows.*;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 回传号与业务结果同时去重，关联只锁本效果和原资格。 */
public interface ConversionInboxMapper {
    Grant grant(@Param("scope") String scope,@Param("source") String source);
    Alias original(@Param("scope") String scope,@Param("source") String source,@Param("id") String id);
    Effect effect(@Param("scope") String scope,@Param("key") String key,@Param("lock") boolean lock);
    int insert(Effect row);
    int bind(Alias row);
    int mark(@Param("e") Effect e,@Param("attribution") String attribution,@Param("settlement") String settlement,@Param("reason") String reason,@Param("next") Long next);
    List<String> pending(@Param("scope") String scope,@Param("now") long now,@Param("limit") int limit);
    Effect audit(@Param("scope") String scope,@Param("owner") long owner,@Param("id") String id);
    List<Effect> page(@Param("scope") String scope,@Param("owner") long owner,@Param("cursor") String cursor,@Param("start") long start,@Param("end") long end,@Param("limit") int limit);
}
