package com.recsys.console.observation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.platform.security.ResourceAccess;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.List;
import java.util.Map;

/** 只装配隔离质量事件，日志和采集均关闭。 */
public class IncidentLab {
    public static IncidentController controller(ObservationMapper mapper, StringRedisTemplate redis,
            ResourceAccess access, DataSourceTransactionManager manager) {
        var settings = new ObservationSettings(false,false,true,true,false,false,
                null,List.of("data-quality"),Map.of(),Map.of());
        var json = new ObjectMapper();
        return new IncidentController(mapper,settings,access,new IncidentPages(redis,json),json,manager);
    }
}
