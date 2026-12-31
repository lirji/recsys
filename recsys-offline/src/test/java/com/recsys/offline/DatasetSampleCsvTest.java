package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetTimeline.Candidate;
import com.recsys.offline.DatasetTimeline.Event;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 逐字节核验 v2 列序、分区与序列，单目标被排除的事件仍进入多目标交互。 */
class DatasetSampleCsvTest {
    private static final String BASIC = "item_pop_norm,item_avg_rating,user_act_norm,user_avg_rating,user_cat_affinity";
    private static final String EXTENDED = BASIC + ",user_cat_cnt_norm,user_cat_ratio,item_rating_std";
    private static final Candidate TARGET = new Candidate(9, "剧情", List.of(0.1, 0.2, 0.3, 0.4, 0.5));
    private static final Candidate OTHER = new Candidate(10, "Action", Collections.nCopies(5, 0.0));
    private static final Event HIGH = new Event(1, 99, 42, true, TARGET, List.of(OTHER), List.of(),
            List.of(7L, 3L), List.of("Drama", "Comedy"));
    private static final Event LOW = new Event(2, 100, 43, false, TARGET, List.of(), List.of(OTHER),
            List.of(), List.of());

    @Test void ratingProxyCountsOnlyHighRatingsAndTheirNegatives() {
        var page = DatasetSampleCsv.render(List.of(HIGH, LOW), false, 5, 100);
        assertEquals("label,user_id,item_id,category," + BASIC + ",split\n"
                + "1,42,9,剧情,0.1,0.2,0.3,0.4,0.5,train\n"
                + "0,42,10,Action,0.0,0.0,0.0,0.0,0.0,train\n",
                new String(page.bytes(), StandardCharsets.UTF_8));
        assertEquals(2, page.rows());
        assertEquals(2, page.train());
        assertEquals(1, page.positive());
        assertEquals(1, page.excluded());
        assertEquals(1, page.shortfall());
    }

    @Test void interactionProxySharesEarlierSequenceAndRespectsSplitBoundary() {
        var page = DatasetSampleCsv.render(List.of(HIGH, LOW), true, 5, 100);
        assertEquals("label_click,label_like,user_id,item_id,category," + BASIC
                + ",seq_items,seq_cats,seq_len,position,split\n"
                + "1,1,42,9,剧情,0.1,0.2,0.3,0.4,0.5,7|3,Drama|Comedy,2,0,train\n"
                + "1,0,43,9,剧情,0.1,0.2,0.3,0.4,0.5,,,0,0,valid\n"
                + "0,0,43,10,Action,0.0,0.0,0.0,0.0,0.0,,,0,0,valid\n",
                new String(page.bytes(), StandardCharsets.UTF_8));
        assertEquals(3, page.rows());
        assertEquals(1, page.train());
        assertEquals(2, page.positive());
        assertEquals(0, page.excluded());
        assertEquals(3, page.shortfall());
    }

    @Test void emptyRatingPageStillCarriesExactExtendedHeader() {
        var target = new Candidate(9, "Comedy", Collections.nCopies(8, 0.5));
        var event = new Event(2, 100, 43, false, target, List.of(), List.of(), List.of(), List.of());
        var page = DatasetSampleCsv.render(List.of(event), false, 8, 100);
        assertEquals("label,user_id,item_id,category," + EXTENDED + ",split\n",
                new String(page.bytes(), StandardCharsets.UTF_8));
        assertEquals(0, page.rows());
        assertEquals(0, page.shortfall());
        assertEquals(1, page.excluded());
        assertThrows(PublicErrorException.class, () -> DatasetSampleCsv.render(List.of(event), false, 5, 100));
    }

    @Test void rejectsInvalidLabelsSequencesCandidatesAndOrder() {
        var nan = new Candidate(8, "Other", Collections.nCopies(5, Double.NaN));
        var delimiter = new Candidate(8, "Other,Cat", Collections.nCopies(5, 0.5));
        for (var values : List.of(List.of(nan), List.of(delimiter), List.of(TARGET), List.of(OTHER, OTHER))) {
            var invalid = new Event(1, 100, 42, true, TARGET, values, List.of(), List.of(), List.of());
            assertThrows(PublicErrorException.class, () -> DatasetSampleCsv.render(List.of(invalid), false, 5, 100));
        }
        for (var invalid : List.of(
                new Event(1, 100, 42, false, TARGET, List.of(OTHER), List.of(), List.of(), List.of()),
                new Event(1, 100, 42, true, TARGET, List.of(), List.of(), List.of(7L), List.of()),
                new Event(1, 100, 42, true, TARGET, List.of(), List.of(OTHER), List.of(10L), List.of("Action")))) {
            assertThrows(PublicErrorException.class, () -> DatasetSampleCsv.render(List.of(invalid), true, 5, 100));
        }
        assertThrows(PublicErrorException.class, () -> DatasetSampleCsv.render(List.of(LOW, HIGH), true, 5, 100));
        assertThrows(PublicErrorException.class, () -> DatasetSampleCsv.render(List.of(HIGH, HIGH), true, 5, 100));
    }
}
