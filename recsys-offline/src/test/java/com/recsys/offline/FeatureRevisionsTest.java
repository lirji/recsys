package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Sample;
import com.recsys.offline.persistence.mapper.jobs.FeatureGenerationMapper.Revision;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeatureRevisionsTest {
    private static final String DATA = "a".repeat(64);

    @Test void deleteNeverMovesBackAndCorrectionCannotRestoreAnOldEvent() {
        var source = new FeatureRevisions();
        source.accept(new Revision(1, "USER", 1, 2000, 4000, null, null), DATA, 3000);
        source.accept(new Revision(2, "USER", 1, 1000, 4001, null, null), DATA, 3000);
        source.accept(new Revision(3, "RATING", 1, 2000, 3000, DATA, 10), DATA, 3000);
        assertNull(source.apply(new Sample(1, 1, 11, 1, "Drama", 2)));
        var recent = new Sample(2, 1, 12, 4, "Drama", 3);
        assertEquals(recent, source.apply(recent));
        source.verify(2);
    }

    @Test void latestVisibleCorrectionIsBoundToItsBatchRowAndEvent() {
        var source = new FeatureRevisions();
        source.accept(new Revision(1, "RATING", 1, 1000, 1000, DATA, 1), DATA, 2000);
        source.accept(new Revision(2, "RATING", 1, 1000, 2000, DATA, 9), DATA, 2000);
        source.accept(new Revision(3, "RATING", 1, 1000, 2001, DATA, 2), DATA, 2000);
        source.accept(new Revision(4, "RATING", 1, 1000, 2000, "b".repeat(64), 3), DATA, 2000);
        assertEquals(4.5, source.apply(new Sample(1, 1, 2, 1, "Drama", 1)).rating());
        source.verify(1);
        source.accept(new Revision(5, "RATING", 3, 1000, 2000, DATA, 9), DATA, 2000);
        assertThrows(PublicErrorException.class, () -> source.verify(1));
    }

    @Test void rejectsDuplicatedCursorButKeepsRepeatedRatingsWithDistinctIds() {
        var mapper = mock(DatasetMapper.class);
        var first = new Sample(1, 1, 7, 4, "Drama", 1);
        var second = new Sample(3, 1, 7, 4, "Drama", 1);
        when(mapper.samples(DATA, 2, 0, 2000)).thenReturn(List.of(first, second));
        assertEquals(8.0, DatasetFeaturesJob.aggregate(mapper, DATA, 2, false, null).hot().get(7L));
        when(mapper.samples(DATA, 2, 0, 2000)).thenReturn(List.of(first, first));
        assertThrows(PublicErrorException.class, () -> DatasetFeaturesJob.aggregate(mapper, DATA, 2, false, null));
    }

    @Test void negativeWatermarkMustNotBeInterpretedAsNoDeletions() {
        assertThrows(PublicErrorException.class, () -> FeatureRevisions.read(null, null, -1, new StringBuilder()));
    }

    @Test void fullyDeletedPageStillAdvancesAndContributesNothing() {
        var mapper = mock(DatasetMapper.class);
        var deleted = IntStream.rangeClosed(1, 2000)
                .mapToObj(i -> new Sample(i, i, 7, 5, "Drama", 1)).toList();
        when(mapper.samples(DATA, 2, 0, 2000)).thenReturn(deleted);
        when(mapper.samples(DATA, 2, 2000, 2000)).thenReturn(List.of(new Sample(2001, 1, 8, 4, "Comedy", 2)));
        var source = new FeatureRevisions();
        source.accept(new Revision(1, "ITEM", 7, 1000, 1000, null, null), DATA, 2000);
        var result = DatasetFeaturesJob.aggregate(mapper, DATA, 2, false, null, source);
        source.verify(2001);
        assertEquals(1, result.rows());
        assertEquals(1, result.users().size());
        assertFalse(result.items().containsKey(7L));
        assertEquals(4.0, result.hot().get(8L));
        assertFalse(result.hot().containsKey(7L));
        var absent = source.absentKeys(result).toList();
        assertEquals(2000, absent.size());
        assertFalse(absent.contains(com.recsys.common.constant.RedisKeys.userFeature(1)));
        assertTrue(absent.contains(com.recsys.common.constant.RedisKeys.itemFeature(7)));
        verify(mapper).samples(DATA, 2, 2001, 2000);
    }
}
