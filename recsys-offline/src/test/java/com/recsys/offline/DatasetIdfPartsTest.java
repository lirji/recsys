package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetIdfParts.Slice;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Document;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Lexeme;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 以跨页重复词、停用词文档和冲突别名核验分片归并协议。 */
class DatasetIdfPartsTest {
    private static DatasetIdfParts parts(DatasetMapper mapper, int size) {
        var movies = IntStream.rangeClosed(1, size)
                .mapToObj(i -> new Movie(i, size + 1L - i, "Movie", "Drama")).toList();
        var summary = new DatasetPreflightJob.Summary(size, 0, 1, 1, "a".repeat(64));
        return new DatasetIdfParts(new DatasetPreflightJob.Snapshot(summary, movies, List.of()), mapper);
    }

    @Test void deduplicatesWithinDocumentAndUsesCompleteCorpusForLog() {
        var mapper = mock(DatasetMapper.class);
        var parts = parts(mapper, 513);
        assertEquals(2, parts.count());
        assertEquals(512, parts.size(0));
        assertEquals(1, parts.size(1));
        when(mapper.documents(anyList())).thenAnswer(call -> {
            List<Movie> page = call.getArgument(0);
            return page.stream().map(movie -> switch ((int) movie.itemId()) {
                case 1 -> new Document(1, "Movies movies", List.of("movi", "movi"));
                case 513 -> new Document(513, "New movies", List.of("new", "movi"));
                default -> new Document(movie.itemId(), "The", List.of());
            }).toList();
        });
        when(mapper.lexemes(List.of("movies", "the"))).thenReturn(List.of(new Lexeme("movies", "movi")));
        when(mapper.lexemes(List.of("movies", "new"))).thenReturn(List.of(new Lexeme("movies", "movi"),
                new Lexeme("new", "new")));
        var first = parts.compute(0);
        assertEquals(Map.of("movi", 1L), first.frequencies());
        assertEquals(first, parts.compute(0));
        assertThrows(UnsupportedOperationException.class, () -> first.frequencies().clear());
        parts.accept(0, first);
        assertThrows(PublicErrorException.class, parts::finish);
        parts.accept(1, parts.compute(1));
        var result = parts.finish();
        assertEquals(513, result.totalDocuments());
        assertEquals(List.of("movi", "movies", "new"), List.copyOf(result.rawTerms().keySet()));
        assertEquals(Math.log(514.0 / 3) + 1, Double.parseDouble(result.rawTerms().get("movies")), 1e-6);
        assertEquals(result.lexemes().get("movi"), result.rawTerms().get("movies"));
    }

    @Test void rejectsConflictWithoutPartiallyApplyingFrequencies() {
        var parts = parts(mock(DatasetMapper.class), 513);
        var first = new Slice(512, Map.of("movi", 512L), Map.of("movies", "movi"));
        assertThrows(PublicErrorException.class, () -> parts.accept(1, first));
        assertThrows(PublicErrorException.class, () -> parts.accept(0, new Slice(512, Map.of("x", 513L), Map.of())));
        parts.accept(0, first);
        assertThrows(PublicErrorException.class, () -> parts.accept(0, first));
        assertThrows(PublicErrorException.class, () -> parts.accept(1, new Slice(1, Map.of("bad", 1L),
                Map.of("movies", "changed"))));
        parts.accept(1, new Slice(1, Map.of("movi", 1L), Map.of()));
        assertEquals(Map.of("movi", "1.000000"), parts.finish().lexemes());
    }

    @Test void dictionaryDriftChangesRegistrationAndBlocksExistingAttempt() {
        var mapper = mock(DatasetMapper.class);
        when(mapper.documents(anyList())).thenReturn(List.of(new Document(1, "Movies", List.of("movi"))));
        when(mapper.lexemes(anyList())).thenReturn(List.of(new Lexeme("movies", "movi")));
        var original = parts(mapper, 1);
        String fixed = original.pin();
        assertEquals(fixed, parts(mapper, 1).pin());
        when(mapper.lexemes(anyList())).thenReturn(List.of(new Lexeme("movies", "movie")));
        assertNotEquals(fixed, parts(mapper, 1).pin());
        assertThrows(PublicErrorException.class, () -> original.compute(0));
    }

    @Test void wrongDocumentAndInterruptionCannotAdvance() {
        var mapper = mock(DatasetMapper.class);
        var parts = parts(mapper, 1);
        when(mapper.documents(anyList())).thenReturn(List.of(new Document(2, "Wrong", List.of("wrong"))));
        assertThrows(PublicErrorException.class, () -> parts.compute(0));
        assertThrows(PublicErrorException.class, () -> parts.compute(1));
        Thread.currentThread().interrupt();
        try {
            assertEquals(ErrorCode.JOB_INTERRUPTED,
                    assertThrows(PublicErrorException.class, () -> parts.compute(0)).errorCode());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(mapper).documents(anyList());
        verifyNoMoreInteractions(mapper);
    }
}
