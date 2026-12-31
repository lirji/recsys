package com.recsys.offline;

import com.recsys.common.embedding.EmbeddingClient;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** 以正交基构造可手算真值，验证跨片聚合、限时与错误分类。 */
class DatasetVectorPartsTest {
    private static final Movie FIRST = new Movie(2, 7, "  First  ", "Drama|Comedy");
    private static final Movie LAST = new Movie(1, Long.MAX_VALUE, "Last", "Action");
    private static final List<Movie> MOVIES = List.of(LAST, FIRST);
    private static final Rating POSITIVE = new Rating(1, 11, 7, 8, 100);

    private static DatasetVectorParts parts(List<Movie> movies, List<Rating> ratings) {
        var summary = new DatasetPreflightJob.Summary(movies.size(), ratings.size(), 1, 200, "a".repeat(64));
        return new DatasetVectorParts(new DatasetPreflightJob.Snapshot(summary, movies, ratings), 100);
    }

    private static float[] axis(int dim, float value) {
        var vector = new float[768];
        vector[dim] = value;
        return vector;
    }

    private record Encoder(boolean localOnly, int dimension, Function<String, float[]> encode)
            implements EmbeddingClient {
        @Override public String modelName() { return "test"; }
        @Override public float[] embedText(String text) { return encode.apply(text); }
    }

    private static void fails(ErrorCode code, Executable call) {
        assertEquals(code, assertThrows(PublicErrorException.class, call).errorCode());
    }

    @Test void fixedEntityBoundariesAndHistoryAcrossTwoItemParts() throws Exception {
        var movies = new ArrayList<Movie>(MOVIES);
        var ratings = new ArrayList<Rating>(List.of(POSITIVE, new Rating(2, 11, Long.MAX_VALUE, 10, 99)));
        for (int i = 127; i >= 1; i--) {
            movies.add(new Movie(movies.size() + 1, i + 7, "Other", "Drama"));
        }
        for (int i = 128; i >= 1; i--) ratings.add(new Rating(ratings.size() + 1, i + 11, 7, 9, 90));
        var parts = parts(movies, ratings);
        assertEquals(List.of(new Step("ITEM_VECTOR", 2), new Step("USER_VECTOR", 2)), parts.steps());
        assertEquals(258, parts.rows());
        assertEquals(128, parts.ids("ITEM_VECTOR", 0).size());
        assertEquals(List.of(Long.MAX_VALUE), parts.ids("ITEM_VECTOR", 1));
        assertEquals(List.of(139L), parts.ids("USER_VECTOR", 1));
        var encoder = new Encoder(true, 768, text -> axis(text.equals("Last Action") ? 1 : 0, 1));
        var vectors = parts.items(0, encoder);
        assertEquals(parts.ids("ITEM_VECTOR", 0), List.copyOf(vectors.keySet()));
        fails(ErrorCode.JOB_INPUT_INVALID, () -> parts.users(0, vectors));
        vectors.putAll(parts.items(1, encoder));
        var users = parts.users(0, vectors);
        assertEquals(parts.ids("USER_VECTOR", 0), List.copyOf(users.keySet()));
        assertEquals(1 / Math.sqrt(2), users.get(11L)[0], 1e-6);
        assertEquals(1 / Math.sqrt(2), users.get(11L)[1], 1e-6);
        assertArrayEquals(axis(0, 1), parts.users(1, vectors).get(139L));
        fails(ErrorCode.JOB_INVALID_ARGUMENT, () -> parts.ids("USER_VECTOR", Integer.MAX_VALUE));
        fails(ErrorCode.JOB_INVALID_ARGUMENT, () -> parts.items(-1, encoder));
        fails(ErrorCode.JOB_INVALID_ARGUMENT, () -> parts.ids("unknown", 0));
    }

    @Test void onlyEligibleUsersAndExactTitleEncoding() throws Exception {
        var low = new Rating(2, 12, 7, 7, 90);
        var late = new Rating(3, 11, Long.MAX_VALUE, 10, 101);
        var parts = parts(MOVIES, List.of(late, low, POSITIVE));
        var calls = new ArrayList<String>();
        var buffer = axis(0, 1);
        var vectors = parts.items(0, new Encoder(true, 768, text -> {
            calls.add(text);
            buffer[0] = calls.size() == 1 ? 1 : -1;
            return buffer;
        }));
        assertEquals(List.of("First Drama Comedy", "Last Action"), calls);
        assertEquals(List.of(11L), parts.ids("USER_VECTOR", 0));
        assertArrayEquals(axis(0, 1), parts.users(0, vectors).get(11L));
        fails(ErrorCode.JOB_NO_BEHAVIOR, () -> parts(MOVIES, List.of(late, low)));
        fails(ErrorCode.JOB_INPUT_INVALID, () -> parts(List.of(LAST), List.of(POSITIVE)));
    }

    @Test void remoteClientInvalidOutputsAndZeroMeanAreRejected() {
        var parts = parts(MOVIES, List.of(POSITIVE, new Rating(2, 11, Long.MAX_VALUE, 10, 90)));
        var remote = new Encoder(false, 768, text -> fail("禁止请求远程服务"));
        fails(ErrorCode.JOB_INVALID_ARGUMENT, () -> parts.items(0, remote));
        fails(ErrorCode.JOB_INVALID_ARGUMENT, () -> parts.items(0, new Encoder(true, 2, remote.encode())));
        for (float[] bad : List.of(new float[767], new float[768], axis(0, 2),
                axis(1, Float.NaN), axis(2, Float.POSITIVE_INFINITY))) {
            fails(ErrorCode.JOB_EXECUTION_FAILED, () -> parts.items(0, new Encoder(true, 768, text -> bad)));
            fails(ErrorCode.JOB_INPUT_INVALID, () -> parts.users(0, Map.of(7L, bad, Long.MAX_VALUE, axis(0, 1))));
        }
        fails(ErrorCode.JOB_INPUT_INVALID, () -> parts.users(0, Map.of(7L, axis(0, 1), Long.MAX_VALUE, axis(0, -1))));
    }

    @Test void interruptedInferenceNeverReturnsAPartAndRetainsTheFlag() {
        var parts = parts(MOVIES, List.of(POSITIVE));
        try {
            fails(ErrorCode.JOB_INTERRUPTED, () -> parts.items(0, new Encoder(true, 768, text -> {
                Thread.currentThread().interrupt();
                return axis(0, 1);
            })));
            assertTrue(Thread.currentThread().isInterrupted());
            fails(ErrorCode.JOB_INTERRUPTED, () -> parts.users(0, Map.of(7L, axis(0, 1))));
        } finally {
            Thread.interrupted();
        }
    }
}
