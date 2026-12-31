package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.*;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static com.recsys.offline.DatasetCfParts.ITEM;
import static com.recsys.offline.DatasetCfParts.USER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 以手算跨片结果核验截断顺序，并与冻结特征的全量构建对照。 */
class DatasetCfPartsTest {
    private static DatasetCfParts parts(List<Rating> ratings) {
        var movies = ratings.stream().map(Rating::itemId).distinct()
                .map(id -> new Movie(1, id, "Movie", "Comedy")).toList();
        var summary = new DatasetPreflightJob.Summary(movies.size(), ratings.size(), 1, 200, "a".repeat(64));
        return new DatasetCfParts(new DatasetPreflightJob.Snapshot(summary, movies, ratings), 100);
    }

    private static void like(List<Rating> ratings, long user, long item) {
        ratings.add(new Rating(ratings.size() + 1, user, item, 8, 100));
    }

    /** 两个用户片中均排不进前五十的物品，在全局归并后排第一。 */
    @Test void globalWinnerAcrossPartitionsAndDeterministicTies() {
        var ratings = new ArrayList<Rating>();
        for (int user = 1; user <= 256; user++) {
            like(ratings, user, 1);
            like(ratings, user, user % 128 == 0 ? Long.MAX_VALUE : user + 1);
        }
        var parts = parts(ratings);
        assertEquals(List.of(new Step(ITEM, 2), new Step(USER, 2)), parts.steps());
        assertEquals(512, parts.rows());
        assertEquals(Long.MAX_VALUE, parts.ids(ITEM, 1).getLast());
        var row = parts.compute(ITEM, 0).get(1L);
        assertEquals(Long.MAX_VALUE, row.getFirst().id());
        assertEquals(2 / Math.log(3) / Math.sqrt(512), row.getFirst().score(), 1e-14);
        assertEquals(LongStream.rangeClosed(2, 50).boxed().toList(), row.stream().skip(1).map(Score::id).toList());
        var unseen = parts.compute(USER, 0).get(1L);
        assertEquals(LongStream.rangeClosed(3, 52).boxed().toList(), unseen.stream().map(Score::id).toList());
        assertEquals(1 / Math.log(257) / 2, unseen.getFirst().score(), 1e-14);
        assertThrows(PublicErrorException.class, () -> parts.ids(ITEM, 2));
        assertThrows(PublicErrorException.class, () -> parts.ids(USER, -1));
        assertThrows(PublicErrorException.class, () -> parts.compute("ITEM_VECTOR", 0));
    }

    @Test void matchesFrozenFullBuildIncludingUnseenItemWithSameIdAsUser() {
        var ratings = new ArrayList<Rating>();
        var positive = new TreeMap<Long, List<Sample>>();
        for (long user : List.of(3L, 4L)) {
            like(ratings, user, 1);
            like(ratings, user, 2);
            like(ratings, user, 7 - user);
        }
        for (var r : ratings) {
            positive.computeIfAbsent(r.userId(), ignored -> new ArrayList<>())
                    .add(new Sample(r.rowNo(), r.userId(), r.itemId(), 4, "Comedy", r.eventSeconds()));
        }
        ratings.add(new Rating(7, 3, 3, 7, 100));
        ratings.add(new Rating(8, 4, 4, 10, 101));
        var mapper = mock(DatasetMapper.class);
        when(mapper.corpus("frozen")).thenReturn(List.of("movie"));
        when(mapper.frequencies("frozen")).thenReturn(List.of(new Frequency("movie", 1)));
        var indexes = DatasetIndexes.build(positive, mapper, "frozen");
        var parts = parts(ratings);
        for (String step : List.of(ITEM, USER)) {
            var expected = ITEM.equals(step) ? indexes.itemCf() : indexes.userCf();
            var actual = parts.compute(step, 0);
            assertEquals(expected.keySet(), actual.keySet());
            actual.forEach((seed, row) -> assertEquals(expected.get(seed),
                    row.stream().collect(Collectors.toMap(Score::id, Score::score))));
        }
        var row = parts.compute(USER, 0).get(3L);
        assertEquals(List.of(3L), row.stream().map(Score::id).toList());
        assertEquals(2 / Math.log(3) / 3, row.getFirst().score(), 1e-14);
    }

    @Test void recentHistoryLimitAndPopularItemSkipKeepEmptyRows() {
        var ratings = new ArrayList<Rating>();
        for (int item = 1; item <= 501; item++) like(ratings, 1, item);
        ratings.add(new Rating(502, 1, 502, 10, 99));
        var parts = parts(ratings);
        assertEquals(501, parts.rows());
        assertEquals(2L, parts.ids(ITEM, 0).getFirst());
        assertEquals(501L, parts.ids(ITEM, 3).getLast());
        ratings.clear();
        for (int user = 1; user <= 1001; user++) like(ratings, user, 1);
        like(ratings, 1, 2);
        assertEquals(List.of(), parts(ratings).compute(USER, 0).get(2L));
    }

    @Test void emptyFeedbackAndInterruptedComputationBlockOutput() {
        assertEquals(ErrorCode.JOB_NO_BEHAVIOR, assertThrows(PublicErrorException.class,
                () -> parts(List.of(new Rating(1, 2, 3, 7, 100)))).errorCode());
        var parts = parts(List.of(new Rating(1, 2, 3, 10, 100)));
        try {
            Thread.currentThread().interrupt();
            assertEquals(ErrorCode.JOB_INTERRUPTED,
                    assertThrows(PublicErrorException.class, () -> parts.compute(ITEM, 0)).errorCode());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
