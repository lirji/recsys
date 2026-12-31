package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.common.feature.FeatureService;
import com.recsys.offline.RatingParity.Probe;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RatingParityTest {
    private static final Map<String,Double> USER = Map.of("user_avg_rating", 3.5, "catavg:A", 3.5);
    private static final Map<String,Double> ITEM = Map.of("item_rating_std", 0d, "item_avg_rating", 4d);
    private static final List<Probe> BATCH = List.of(new Probe(12, 3, "A", USER, ITEM));

    private FeatureService online(Map<String,Double> user, Map<String,Double> item) {
        return new FeatureService() {
            public Map<String,Double> userFeatures(long id) { assertEquals(12, id); return user; }
            public Map<String,Double> itemFeatures(long id) { assertEquals(3, id); return item; }
        };
    }

    @Test void missingZeroAndFallbackEqualToMeanAreStillDifferences() {
        var service = online(Map.of("user_avg_rating", 3.5), Map.of("item_avg_rating", 4d));
        var report = RatingParity.compare(service, BATCH, 8);
        assertFalse(report.passed());
        assertEquals(Map.of("user_cat_affinity", 1, "item_rating_std", 1), report.missing());
        assertTrue(report.values().isEmpty());
        assertEquals(Map.of("user_cat_affinity", 1), RatingParity.compare(service, BATCH, 5).missing());
    }

    @Test void extendedDriftDoesNotChangeBasicOrder() {
        var service = online(USER, Map.of("item_rating_std", 0.01, "item_avg_rating", 4d));
        assertTrue(RatingParity.compare(service, BATCH, 5).passed());
        var report = RatingParity.compare(service, BATCH, 8);
        assertFalse(report.passed());
        assertEquals(Map.of("item_rating_std", 1), report.values());
        assertFalse(RatingParity.compare(online(USER, Map.of("item_rating_std", Double.NaN,
                "item_avg_rating", 4d)), BATCH, 8).passed());
    }

    @Test void deletedHashWithOnlyUnusedFieldsCannotPass() {
        var removed = List.of(new Probe(12, 3, "A", Map.of(), ITEM));
        assertTrue(RatingParity.compare(online(Map.of(), ITEM), removed, 8).passed());
        var report = RatingParity.compare(online(Map.of("other", 0d), ITEM), removed, 8);
        assertFalse(report.passed());
        assertEquals(1, report.deletions());
        assertThrows(PublicErrorException.class, () -> RatingParity.compare(online(USER, ITEM), List.of(), 8));
    }
}
