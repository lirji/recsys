package com.recsys.recengine.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendItem;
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
        var cache=new RecCache(redis,new ObjectMapper(),new RecEngineProperties(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        var first=new RecCache.Scope(1,"home",1,"v1");
        cache.put(first,List.of(new RecommendItem(1,.5,List.of("HOT"),null,"old")),"original");
        var saved=ArgumentCaptor.forClass(String.class);
        verify(values).set(eq("cache:recommend:v2:version:djE:1:1:aG9tZQ"),saved.capture(),eq(Duration.ofSeconds(300)));
        when(values.get(anyString())).thenReturn(saved.getValue());
        assertThat(cache.get(first).bucketTag()).isEqualTo("original");
        assertThat(cache.get(first).items().getFirst().exposureId()).isNull();
        assertThat(cache.get(new RecCache.Scope(1,"home",1,"v2"))).isNull();
        assertThat(cache.get(new RecCache.Scope(1,"home",3,"v1"))).isNull();
        assertThat(cache.get(new RecCache.Scope(2,"home",1,"v1"))).isNull();
        when(values.get(anyString())).thenReturn("{").thenThrow(new IllegalStateException());
        assertThat(cache.get(first)).isNull();
        assertThat(cache.get(first)).isNull();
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

    /** 20 从旧覆盖迁入首版后，按真实序列化格式回读，核实自然与广告各层盐的边界。 */
    @Test void frozenOverridesPreserveThousandAssignments() {
        var base=new ExperimentProperties();
        var legacy=mock(ExperimentOverrideService.class);
        when(legacy.globalEnabled()).thenReturn(true);
        var values=new LinkedHashMap<String,Object>();
        values.put("enabled","true");
        for(String name:List.of("rank","recall","ad")) {
            var layer=new ExperimentProperties.Layer();
            layer.setSalt("b2-"+name);
            var control=new ExperimentProperties.Variant();
            control.setWeight(37);
            var treatment=new ExperimentProperties.Variant();
            treatment.setName("next");
            treatment.setWeight(0);
            layer.setVariants(List.of(control,treatment));
            base.getLayers().put(name,layer);
            values.put(name+".next.weight","63");
            when(legacy.layerEnabled(name)).thenReturn(true);
            when(legacy.variantWeight(name,"default")).thenReturn(null);
            when(legacy.variantWeight(name,"next")).thenReturn(63);
        }
        var old=new ExperimentService(base,legacy);
        var text=new VersionPayload(base,values).frozen();
        var restored=VersionPayload.restore(text,VersionPayload.digest(text));
        var authority=mock(ExperimentAuthority.class);
        when(authority.loaded()).thenReturn(new ExperimentAuthority.Loaded("v1",1,restored));
        var service=new ExperimentService(base,null);
        ReflectionTestUtils.setField(service,"authority",authority);
        var frozen=service.freeze(null);
        var covered=new HashSet<Integer>();
        for(long user=1;user<=1000;user++) {
            var before=old.assign(user,"feed");
            var after=frozen.assign(user,"feed");
            assertThat(after.bucketTag()).isEqualTo(before.bucketTag());
            assertThat(frozen.adVariant(user).getName()).isEqualTo(old.adVariant(user).getName());
            int bucket=Math.floorMod((user+"|b2-rank").hashCode(),100);
            covered.add(bucket);
            assertThat(after.variant("rank")).isEqualTo(bucket<37?"default":"next");
        }
        assertThat(covered).contains(0,36,37,99);
        assertThatThrownBy(()->VersionPayload.restore(text+" ",VersionPayload.digest(text)))
                .isInstanceOf(PublicHttpException.class);
    }
}
