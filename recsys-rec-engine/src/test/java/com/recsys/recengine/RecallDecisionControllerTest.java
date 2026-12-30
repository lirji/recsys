package com.recsys.recengine;

import com.recsys.common.constant.*;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recall.RecallProperties;
import com.recsys.recall.channel.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.*;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecallDecisionControllerTest {
    @Test @SuppressWarnings("unchecked")
    void realChannelsReadOnlyOneFrozenSeedAndRefuseManifestChanges() throws Exception {
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> strings=mock(ValueOperations.class);
        ZSetOperations<String,String> sets=mock(ZSetOperations.class);
        when(redis.opsForValue()).thenReturn(strings);
        when(redis.opsForZSet()).thenReturn(sets);
        var release=new FeatureRelease("test",UUID.randomUUID());
        String m="v3|"+"a".repeat(64)+"|1".repeat(11)+"|"+"b".repeat(64);
        when(strings.get(release.manifest())).thenReturn(m);
        var source=mock(RecentPositiveItemsSource.class);
        when(source.recentPositiveItems(7,20)).thenReturn(List.of(9L));
        var props=new RecallProperties();
        var left=new I2iRecaller(source,redis,props);
        var right=new SwingRecaller(source,redis,props);
        left.bindRelease(release.id(),"v2");
        right.bindRelease(release.id(),"v2");
        String key=release.prefix()+RedisKeys.i2i(9);
        when(sets.reverseRangeWithScores(eq(key),eq(0L),anyLong())).thenReturn(Set.of(
                new DefaultTypedTuple<>("40",0.5),new DefaultTypedTuple<>("3",0.5)));
        when(sets.reverseRangeWithScores(eq(release.prefix()+RedisKeys.swing(9)),eq(0L),anyLong()))
                .thenThrow(new RuntimeException("unavailable"));
        var access=mock(ResourceAccess.class);
        when(access.scope()).thenReturn("test");
        var controller=new RecallDecisionController(source,left,right,redis,access,props,7,release.id());
        try {
            var request=new MockHttpServletRequest("POST", "/api/debug/decisions");
            request.setQueryString("mode=recall&userId=9");
            assertThrows(PublicHttpException.class,()->controller.compare(request));
            verifyNoInteractions(access,source);
            request.setQueryString("mode=recall");
            var result=controller.compare(request);
            assertEquals(List.of("3","40"),result.i2i().items());
            assertEquals("FAILED",result.swing().status());
            verify(source).recentPositiveItems(7,20);
            verifyNoMoreInteractions(source);
            verify(access,times(2)).require("observation","recall-decision/7","view");
            verify(sets,times(2)).reverseRangeWithScores(anyString(),eq(0L),anyLong());
            verifyNoMoreInteractions(sets);
            when(strings.get(release.manifest())).thenReturn(m,"changed");
            assertThrows(PublicHttpException.class,()->controller.compare(request));
            when(access.scope()).thenReturn("elsewhere");
            assertThrows(PublicHttpException.class,()->controller.compare(request));
        } finally { controller.stop(); }
    }
}
