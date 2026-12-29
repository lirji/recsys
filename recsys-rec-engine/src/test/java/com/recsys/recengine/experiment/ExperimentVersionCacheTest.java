package com.recsys.recengine.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recengine.RecCache;
import com.recsys.recengine.RecEngineProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 模拟旧值被误拷贝到新键，以及在途决策遇到版本推进。 */
class ExperimentVersionCacheTest {
    @Test void verifiesEnvelope() {
        var redis=mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String,String> values=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var cache=new RecCache(redis,new ObjectMapper(),new RecEngineProperties());
        var result=new RecommendResponse(1,"home",List.of(),"trace",null);
        cache.put(1,"home",result,"original","v1");
        var saved=ArgumentCaptor.forClass(String.class);
        verify(values).set(eq("cache:rec-version:v1:1:home"),saved.capture(),any(Duration.class));
        when(values.get(anyString())).thenReturn(saved.getValue());
        assertThat(cache.get(1,"home","v1").bucketTag()).isEqualTo("original");
        assertThat(cache.get(1,"home","v2")).isNull();
    }

    @Test void pinsOneDecision() {
        var base=new ExperimentProperties();
        var layer=new ExperimentProperties.Layer();
        var baseline=new ExperimentProperties.Variant();
        baseline.setWeight(0);
        var test=new ExperimentProperties.Variant();
        test.setName("test");
        layer.setVariants(List.of(baseline,test));
        base.setLayers(Map.of("ad",layer));
        var authority=mock(ExperimentAuthority.class);
        when(authority.loaded()).thenReturn(new ExperimentAuthority.Loaded("v1",1,new VersionPayload(base,Map.of())),
                new ExperimentAuthority.Loaded("v2",2,new VersionPayload(base,Map.of("enabled",true))));
        var experiments=new ExperimentService(base,null);
        ReflectionTestUtils.setField(experiments,"authority",authority);
        var before=experiments.freeze(null);
        assertThat(experiments.adVariant(42).getName()).isEqualTo("test");
        assertThat(before.adVariant(42).getName()).isEqualTo("default");
        var admin=new ExperimentAdminController(null,null,base);
        ReflectionTestUtils.setField(admin,"versions",authority);
        assertThatThrownBy(admin::clear).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->admin.setGlobalEnabled(true)).isInstanceOf(PublicHttpException.class);
    }
}
