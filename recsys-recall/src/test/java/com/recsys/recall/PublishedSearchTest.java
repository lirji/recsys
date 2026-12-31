package com.recsys.recall;

import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.embedding.VectorRevision;
import com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper;
import com.recsys.recall.persistence.model.VectorMatch;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublishedSearchTest {
    @Test void catalogOnlyUsesProfilesAndRejectsOtherSpaces() {
        var sql = mock(PublishedVectorMapper.class);
        var revision = VectorRevision.publicMovies("local48");
        when(sql.ready(revision)).thenReturn(true);
        when(sql.hasProfile(revision, 7)).thenReturn(1);
        var index = new PublishedVectorIndex(sql, null, revision.scope(), revision.dataset(),
                revision.cutoffSeconds(), revision.version());
        assertEquals(1, index.hasProfile(7));
        assertTrue(index.byQuery("private", 2).isEmpty());
        assertThrows(IllegalStateException.class, () -> index.byLocalQuery("private", 2,
                revision.scope(), revision.dataset(), 0));
        verify(sql, never()).byQuery(any(), any(), anyInt());
        assertThrows(IllegalStateException.class, () -> new PublishedVectorIndex(sql, null,
                revision.scope(), "a".repeat(64), revision.cutoffSeconds(), revision.version()));
        assertThrows(IllegalStateException.class, () -> new PublishedVectorIndex(sql, null,
                revision.scope(), revision.dataset(), revision.cutoffSeconds(), "b".repeat(64)));
    }

    @Test void neverPassPersonalTextToOtherSpaceOrRemoteClient() {
        var client=mock(EmbeddingClient.class);
        var sql=mock(PublishedVectorMapper.class);
        when(client.indexSpace()).thenReturn("fixture");
        when(client.dimension()).thenReturn(768);
        String data="a".repeat(64);
        var revision=VectorRevision.of("lab",data,1,client);
        when(sql.ready(revision)).thenReturn(true);
        var index=new PublishedVectorIndex(sql,client,"lab",data,1,revision.version());
        assertThrows(IllegalStateException.class,()->index.byLocalQuery("词",1,"lab",data,.5));
        when(client.localOnly()).thenReturn(true);
        assertThrows(IllegalStateException.class,()->index.byLocalQuery("词",1,"other",data,.5));
        assertThrows(IllegalStateException.class,()->index.byLocalQuery("词",1,"lab","b".repeat(64),.5));
        verify(client,never()).embedText(anyString());
        when(client.embedText("词")).thenReturn(new float[768]);
        assertThrows(IllegalStateException.class,()->index.byLocalQuery("词",1,"lab",data,.5));
        verify(sql,never()).byQuery(any(),any(),anyInt());
        var v=new float[768];v[0]=1;
        when(client.embedText("词")).thenReturn(v);
        when(sql.byQuery(eq(revision),any(),eq(3))).thenReturn(List.of(
                new VectorMatch(5,.8),new VectorMatch(1,.8),new VectorMatch(7,.1)));
        var hits=index.byLocalQuery("词",3,"lab",data,.5);
        assertEquals(List.of(1L,5L),hits.stream().map(h->h.itemId()).toList());
        assertTrue(index.byLocalQuery("词",3,"lab",data,.9).isEmpty());
    }
    @Test void tokenizerNormalizesUnicodeAndKeepsTailAndCodepoints() {
        assertArrayEquals(CrossEncoderReranker.encode("Ａ-１ 𠀀"),CrossEncoderReranker.encode("a1𠀀"));
        assertArrayEquals(CrossEncoderReranker.encode("a".repeat(24)+"b".repeat(8)),
                CrossEncoderReranker.encode("a".repeat(24)+"X"+"b".repeat(8)));
        assertThrows(IllegalArgumentException.class,()->CrossEncoderReranker.encode("???"));
    }
}
