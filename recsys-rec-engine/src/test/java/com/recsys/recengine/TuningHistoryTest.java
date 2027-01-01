package com.recsys.recengine;

import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TuningHistoryTest {
    @Test void readDoesNotWarmCacheOrExposeOtherValuesAndRechecksAccess() {
        var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        var service = new DynamicTuningService(redis);
        service.track = true;
        var access = mock(ResourceAccess.class);
        var api = new TuningHistoryController(access,service,new RecEngineProperties());
        assertTrue(api.history(Map.of()).getBody().snapshots().isEmpty());
        verifyNoInteractions(redis);
        when(redis.opsForHash().entries(anyString())).thenReturn(Map.of("fusion.pop-debias.beta","0.7","private","hidden"));
        assertEquals(0.7, service.getDouble("fusion.pop-debias.beta",0));
        var result = api.history(Map.of()).getBody();
        assertEquals("0.7",result.snapshots().getFirst().fields().getFirst().effective());
        assertFalse(result.toString().contains("hidden"));
        assertThrows(PublicHttpException.class, () -> api.history(Map.of("scope","other")));
        verify(access,times(3)).require("console_operation","tuning/rec-engine","view");
    }
}
