package com.recsys.query;

import com.recsys.common.constant.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.recsys.query.persistence.mapper.LexemeMapper;
import com.recsys.query.persistence.model.LexemeAlias;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdfWeighterTest {

    @Test
    @SuppressWarnings("unchecked")
    void pinnedDictionaryCannotFallBackToOtherGenerations() {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        ObjectProvider<LexemeMapper> mapper = mock(ObjectProvider.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        var selected = new com.recsys.common.constant.FeatureRelease("demo", java.util.UUID.randomUUID());
        org.springframework.data.redis.core.ValueOperations<String, String> values =
                mock(org.springframework.data.redis.core.ValueOperations.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        when(provider.getObject()).thenReturn(redis);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForHash()).thenReturn(hashes);
        when(values.get(selected.manifest())).thenReturn("v3|" + "1".repeat(64) + "|1".repeat(11) + "|" + "2".repeat(64));
        when(hashes.entries(RedisKeys.IDF_TERMS)).thenReturn(Map.of("news", "100"));
        when(hashes.entries(selected.prefix() + RedisKeys.IDF_TERMS)).thenReturn(Map.of("news", "1.75"));
        var table = new IdfWeighter(provider, mapper, new QueryProperties());
        table.bindRelease(selected.id(), "v2");
        assertThat(table.weight("news")).isEqualTo(1.75);
        verify(hashes, org.mockito.Mockito.never()).entries(RedisKeys.IDF_TERMS);
        verify(hashes).entries(selected.prefix() + RedisKeys.IDF_LEXEMES);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unknownRawInflectionFallsBackToCanonicalPostgresLexeme() {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        ObjectProvider<LexemeMapper> mapperProvider = mock(ObjectProvider.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        LexemeMapper mapper = mock(LexemeMapper.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);
        when(mapperProvider.getIfAvailable()).thenReturn(mapper);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.entries(RedisKeys.IDF_TERMS)).thenReturn(Map.of("movie", "2.250000"));
        when(hashes.entries(RedisKeys.IDF_LEXEMES))
                .thenReturn(Map.of("movi", "2.250000", "studi", "3.500000"));
        when(mapper.canonicalize(any()))
                .thenReturn(List.of(
                        new LexemeAlias("movies", "movi"),
                        new LexemeAlias("studies", "studi")));

        IdfWeighter weighter = new IdfWeighter(redisProvider, mapperProvider, new QueryProperties());

        assertThat(weighter.weight("movie")).isEqualTo(2.25);
        assertThat(weighter.weights(List.of("movies", "studies")))
                .containsEntry("movies", 2.25).containsEntry("studies", 3.5);
        assertThat(weighter.weight("unseen")).isEqualTo(1.0);
        verify(mapper, times(2)).canonicalize(any());
    }
}
