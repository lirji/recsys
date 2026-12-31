package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetTimeline.Candidate;
import com.recsys.offline.DatasetTimeline.Event;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Movie;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class DatasetTimelineTest {
    private static DatasetPreflightJob.Snapshot snapshot(int items, List<Rating> ratings) {
        var movies = IntStream.rangeClosed(1, items)
                .mapToObj(i -> new Movie(i, i, "Title", i == 1 ? "(no genres listed)" : "Drama|Action")).toList();
        var summary = new DatasetPreflightJob.Summary(items, ratings.size(), 1, 100, "a".repeat(64));
        return new DatasetPreflightJob.Snapshot(summary, movies, ratings);
    }

    /** 跨片同秒评分只能排除负样本，不能提早进入历史或物品特征。恢复也遵循同一规则。 */
    @Test void sameSecondSpansPartsAndResumeReplaysBothRandomStreams() {
        var ratings = new ArrayList<Rating>();
        for (int row = 1; row < DatasetTimeline.SIZE; row++) {
            ratings.add(new Rating(row, row + 2L, 4, row % 2 == 0 ? 4 : 10, 1));
        }
        ratings.add(new Rating(2048, 1, 1, 8, 2));
        ratings.add(new Rating(2049, 1, 2, 10, 2));
        ratings.add(new Rating(2050, 2, 1, 6, 2));
        ratings.add(new Rating(2051, 1, 3, 10, 3));
        Collections.reverse(ratings);
        var source = snapshot(8, ratings);
        var line = new DatasetTimeline(source, 3, 8);
        assertEquals(2051, line.rows());
        assertEquals(2, line.count());
        assertEquals(3, line.size(1));
        assertEquals(2, line.split());
        var left = line.next(0).getLast();
        var right = line.next(1);
        for (var event : List.of(left, right.getFirst())) {
            assertEquals(List.of(), event.history());
            assertEquals(List.of(0.0, .7, 0.0, .7, .7, 0.0, 0.0, 0.0), event.target().dense());
            for (var negatives : List.of(event.singleNegatives(), event.multiNegatives())) {
                assertEquals(2, negatives.stream().map(Candidate::item).distinct().count());
                assertTrue(negatives.stream().allMatch(c -> c.item() > 2));
            }
        }
        assertEquals(0.0, right.get(1).target().dense().getFirst());
        assertEquals(List.of(1L, 2L), right.getLast().history());
        assertEquals(List.of("Unknown", "Drama"), right.getLast().categories());
        assertEquals(.9, right.getLast().target().dense().get(3));
        assertEquals(1.0, right.getLast().target().dense().get(4));
        assertEquals(.5, right.getLast().target().dense().get(6));

        var resumed = new DatasetTimeline(source, 3, 8);
        resumed.skip(0);
        assertEquals(right, resumed.next(1));
        assertThrows(PublicErrorException.class, () -> resumed.skip(1));
    }

    @Test void noFutureStatisticsAndFixedDimensionLayouts() {
        var first = new Rating(1, 1, 1, 4, 1);
        var next = new Rating(2, 1, 2, 8, 2);
        var later = new Rating(3, 2, 2, 10, 3);
        var source = snapshot(3, List.of(later, next, first));
        var five = new DatasetTimeline(source, 2, 5).next(0);
        var eight = new DatasetTimeline(source, 3, 8).next(0);
        assertEquals(five, new DatasetTimeline(source, 3, 5).next(0).subList(0, 2));
        assertFalse(five.getFirst().liked());
        assertTrue(five.getFirst().singleNegatives().isEmpty());
        assertTrue(five.getLast().liked());
        assertEquals(List.of(3L), five.getLast().singleNegatives().stream().map(Candidate::item).toList());
        assertTrue(five.getLast().history().isEmpty());
        assertEquals(.4, five.getLast().target().dense().get(3));
        assertEquals(5, five.getLast().target().dense().size());
        assertEquals(8, eight.get(1).target().dense().size());
        assertEquals(five.getLast().target().dense(), eight.get(1).target().dense().subList(0, 5));
        assertEquals(.8, eight.getLast().target().dense().get(1));
    }

    @Test void globalBoundaryAndHistoryAreIndependentOfTarget() {
        var ratings = IntStream.rangeClosed(1, 25).mapToObj(i -> new Rating(i, 1, i, 10, i)).toList();
        var timeline = new DatasetTimeline(snapshot(25, ratings), 25, 5);
        assertEquals(21, timeline.split());
        Event last = timeline.next(0).getLast();
        assertEquals(LongStream.rangeClosed(5, 24).boxed().toList(), last.history());
        assertTrue(last.singleNegatives().isEmpty());
        assertTrue(last.multiNegatives().isEmpty());
    }

    @Test void invalidDataOutOfSequenceAndInterruptStopProcessing() {
        var first = new Rating(1, 1, 1, 8, 1);
        var source = snapshot(2, List.of(first, new Rating(2, 1, 2, 8, 2)));
        assertThrows(PublicErrorException.class, () -> new DatasetTimeline(source, 2, 6));
        assertThrows(PublicErrorException.class, () -> new DatasetTimeline(source, 1, 5));
        assertThrows(PublicErrorException.class, () -> new DatasetTimeline(snapshot(1, source.ratings()), 2, 5));
        var timeline = new DatasetTimeline(source, 2, 5);
        assertThrows(PublicErrorException.class, () -> timeline.next(1));
        Thread.currentThread().interrupt();
        try {
            assertEquals(ErrorCode.JOB_INTERRUPTED,
                    assertThrows(PublicErrorException.class, () -> timeline.next(0)).errorCode());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertThrows(PublicErrorException.class, () -> timeline.next(0));
    }
}
