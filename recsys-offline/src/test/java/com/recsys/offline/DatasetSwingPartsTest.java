package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/** 手算完整用户对交集，验证跨片权重、同分顺序和断点恢复。 */
class DatasetSwingPartsTest {
    private static DatasetSwingParts parts(List<Rating> ratings) {
        var movies = ratings.stream().map(Rating::itemId).distinct()
                .map(id -> new Movie(1, id, "Movie", "Comedy")).toList();
        var summary = new DatasetPreflightJob.Summary(movies.size(), ratings.size(), 1, 200, "a".repeat(64));
        return new DatasetSwingParts(new DatasetPreflightJob.Snapshot(summary, movies, ratings), 100);
    }

    private static void like(List<Rating> ratings, long user, long... items) {
        for (long item : items) ratings.add(new Rating(ratings.size() + 1, user, item, 8, 100));
    }

    @Test void denseInputFailsBeforePublishingAPartialGraph() {
        var ratings = new ArrayList<Rating>();
        for (int user = 1; user <= 3; user++) like(ratings, user, 1, 2);
        var movies = List.of(new Movie(1, 1, "A", "Comedy"), new Movie(2, 2, "B", "Comedy"));
        var summary = new DatasetPreflightJob.Summary(2, 6, 1, 100, "a".repeat(64));
        var snapshot = new DatasetPreflightJob.Snapshot(summary, movies, ratings);
        var tooDense = new DatasetSwingParts(snapshot, 100, 5);
        assertThrows(PublicErrorException.class, () -> tooDense.compute(0));
        assertThrows(PublicErrorException.class, () -> tooDense.compute(0));
        assertEquals(2, new DatasetSwingParts(snapshot, 100, 6).compute(0).size());
    }

    @Test void entireOverlapDeterminesWeightEvenWhenLastPartIsComputedFirst() {
        var ratings = new ArrayList<Rating>();
        like(ratings, 1, 1, 2, Long.MAX_VALUE);
        like(ratings, 2, 1, 2, Long.MAX_VALUE);
        like(ratings, 3, 1, Long.MAX_VALUE);
        like(ratings, 4, LongStream.rangeClosed(3, 128).toArray());
        ratings.add(new Rating(135, 3, 2, 7, 100));
        ratings.add(new Rating(136, 3, 2, 10, 101));
        var parts = parts(ratings);
        assertEquals(List.of(new Step("SWING", 2)), parts.steps());
        assertEquals(129, parts.rows());
        assertEquals(List.of(Long.MAX_VALUE), parts.ids(1));
        var last = parts.compute(1);
        var scores = last.get(Long.MAX_VALUE);
        assertEquals(List.of(1L, 2L), scores.stream().map(Score::id).toList());
        assertEquals(1.0 / 4 + 2.0 / 3, scores.getFirst().score(), 1e-14);
        assertEquals(.25, scores.getLast().score());
        var first = parts.compute(0);
        assertEquals(128, first.size());
        assertTrue(first.get(128L).isEmpty());
        assertEquals(List.of(new Score(1, .25), new Score(Long.MAX_VALUE, .25)), first.get(2L));
        assertEquals(last, parts.compute(1));
        assertEquals(last, parts(ratings).compute(1));
    }

    /** 最后加入的候选从三对用户获得权重，不允许按早期贡献提前裁掉。 */
    @Test void topFiftyAfterAllUserPairsBreaksTiesByItemId() {
        var ratings = new ArrayList<Rating>();
        for (int item = 2; item <= 53; item++) {
            like(ratings, item * 2L, 1, item);
            like(ratings, item * 2L + 1, 1, item);
        }
        like(ratings, 150, 1, 53);
        var row = parts(ratings).compute(0).get(1L);
        assertEquals(50, row.size());
        assertEquals(new Score(53, 1.0), row.getFirst());
        assertEquals(LongStream.rangeClosed(2, 50).boxed().toList(), row.stream().skip(1).map(Score::id).toList());
    }

    @Test void overlapLimitAppliesBeforePartitioning() {
        var ratings = new ArrayList<Rating>();
        for (long user : List.of(1L, 2L)) like(ratings, user, LongStream.rangeClosed(1, 200).toArray());
        assertEquals(new Score(2, 1.0 / 201), parts(ratings).compute(0).get(1L).getFirst());
        like(ratings, 1, 201);
        like(ratings, 2, 201);
        assertTrue(parts(ratings).compute(0).get(1L).isEmpty());
    }

    @Test void invalidPartAndInterruptNeverReturnPartialRows() {
        assertEquals(ErrorCode.JOB_NO_BEHAVIOR, assertThrows(PublicErrorException.class,
                () -> parts(List.of(new Rating(1, 2, 3, 7, 100)))).errorCode());
        var parts = parts(List.of(new Rating(1, 2, 3, 8, 100)));
        assertThrows(PublicErrorException.class, () -> parts.compute(-1));
        assertThrows(PublicErrorException.class, () -> parts.ids(1));
        try {
            Thread.currentThread().interrupt();
            assertEquals(ErrorCode.JOB_INTERRUPTED,
                    assertThrows(PublicErrorException.class, () -> parts.compute(0)).errorCode());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), parts.compute(0).get(3L));
    }
}
