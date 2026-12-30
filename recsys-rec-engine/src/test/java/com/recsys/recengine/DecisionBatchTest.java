package com.recsys.recengine;

import com.recsys.common.recall.RecallChannel;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.rank.*;
import com.recsys.platform.web.PublicHttpException;
import static org.mockito.Mockito.*;
import com.recsys.recall.channel.NeighborRecall;
import java.util.*;
import org.junit.jupiter.api.Test;

import static com.recsys.recengine.DiagnosticSnapshotReader.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionBatchTest {
    private final DiagnosticWorkers workers = new DiagnosticWorkers(4,1000);
    @org.junit.jupiter.api.AfterEach void stop() { workers.close(); }

    private static final List<String> CHANNELS = List.of("I2I","SWING");

    @Test void invalidOrMissingIndexIsNotAnEmptyResult() {
        for (String name : CHANNELS) {
            for (var corrupt : List.of(Map.of(52L,List.of(new Hit(7,.1))),
                    Map.of(52L,List.of(new Hit(7,Double.NaN)),51L,List.of(new Hit(9,.5))),
                    Map.of(52L,List.of(new Hit(7,.2),new Hit(7,.1)),51L,List.of(new Hit(9,.5))))) {
                var index = new HashMap<>(INDEX);
                index.put(name,corrupt);
                var batch = DiagnosticComparisons.recallBatch("r","d",CHANNELS,3,index,workers);
                assertFalse(batch.comparable());
                assertNull(batch.diff());
                var failed = batch.sides().get(CHANNELS.indexOf(name));
                assertEquals("UNAVAILABLE",failed.status());
                assertTrue(failed.items().isEmpty());
                assertEquals("OK",batch.sides().get(1-CHANNELS.indexOf(name)).status());
            }
        }
    }

    @Test void stableInputAndTiesUseNumericIdBeforeTruncation() {
        var index = new HashMap<>(INDEX);
        index.put("I2I",Map.of(52L,List.of(new Hit(9,.8),new Hit(3,.8)),51L,List.of(new Hit(9,.6))));
        var first = DiagnosticComparisons.recallBatch("r","d",CHANNELS,1,index,workers);
        var second = DiagnosticComparisons.recallBatch("r","d",CHANNELS,1,index,workers);
        assertNotEquals(first.batchId(),second.batchId());
        assertEquals(first.diff(),second.diff());
        assertEquals(first.sides().getFirst().items(),second.sides().getFirst().items());
        assertEquals("3",first.sides().getFirst().items().getFirst().get("itemId"));
        assertEquals(first.sides().getFirst().artifact(),second.sides().getFirst().artifact());
        assertNotEquals(first.sides().getFirst().artifact(),first.sides().getLast().artifact());
        for (String name : CHANNELS) {
            index.put(name,Map.of(52L,List.of(),51L,List.of()));
            var batch = DiagnosticComparisons.recallBatch("r","d",CHANNELS,3,index,workers);
            assertTrue(batch.comparable());
            assertEquals(name.equals("I2I") ? Double.valueOf(0) : null,((Map<?,?>)batch.diff()).get("jaccard"));
        }
    }

    @Test void fixedRuleMatchesLegacyScoresAndRejectsIncompleteInputs() {
        var ids = List.of(9L,3L,7L,8L);
        var snapshot = read("feed",ids);
        assertEquals(snapshot.digest(),read("feed",ids).digest());
        assertNotEquals(snapshot.digest(),read("feed",ids.reversed()).digest());
        var features = mock(FeatureService.class);
        var content = mock(ContentService.class);
        when(features.userFeatures(7)).thenReturn(PROFILE);
        when(features.itemFeatures(ids)).thenReturn(snapshot.features());
        when(content.findByIds(ids)).thenReturn(snapshot.items());
        var legacy = RankComparison.compare(7,ids,features,content,
                new RuleRankService(features,content,new RankProperties()),null);
        var rows = DiagnosticComparisons.natural(snapshot,"v1/none");
        assertEquals(ids.size(),rows.size());
        for (int i=0;i<ids.size();i++) {
            var expected = legacy.rows().get(i);
            assertEquals(expected.itemId(),rows.get(i).itemId());
            assertEquals(Math.round(expected.ruleScore()*10000d)/10000d,rows.get(i).score());
        }
        verify(features).userFeatures(7);
        verify(features).itemFeatures(ids);
        verify(content).findByIds(ids);
        var missing = new Snapshot(ids,snapshot.items(),Map.of(),snapshot.vectors(),snapshot.digest());
        for (String method : List.of("v1/none","v1/diversity"))
            assertThrows(PublicHttpException.class,() -> DiagnosticComparisons.natural(missing,method));
        assertThrows(PublicHttpException.class,() -> DiagnosticComparisons.natural(snapshot,"v1/other"));
    }

    @Test void liveMergeKeepsFirstSeenOrderAndLargestScore() {
        for (var channel : List.of(RecallChannel.I2I,RecallChannel.SWING)) {
            var items = NeighborRecall.collect(channel,SEEDS,11,(seed,limit,sink) -> {
                assertEquals(5,limit);
                sink.accept(9L,.2);
                sink.accept(7L,seed==52L ? .3 : .9);
            });
            assertEquals(2,items.size());
            assertEquals(9,items.getFirst().itemId());
            assertEquals(.9,items.getLast().recallScore());
            assertEquals(channel,items.getLast().channel());
        }
    }

    @Test void invalidVectorsAndIncompleteDppCannotBecomeFullRankings() {
        var base = read("feed",IDS);
        var rows = new HashMap<>(base.vectors());
        for (String strategy : List.of("v1/mmr","v1/dpp")) {
            assertEquals(IDS.size(),DiagnosticComparisons.natural(base,strategy).size());
            for (var row : Arrays.asList(null,List.of(1f),List.of(0f,0f,0f,0f,0f,0f),List.of(Float.NaN,1f,0f,0f,0f,0f))) {
                if (row == null) rows.remove(9L);
                else rows.put(9L,row);
                var invalid = new Snapshot(IDS,base.items(),base.features(),Map.copyOf(rows),base.digest());
                assertThrows(IllegalArgumentException.class,()->DiagnosticComparisons.natural(invalid,strategy));
            }
        }
        rows.put(9L,rows.get(7L));
        var singular = new Snapshot(IDS,base.items(),base.features(),rows,base.digest());
        assertThrows(PublicHttpException.class,()->DiagnosticComparisons.natural(singular,"v1/dpp"));
    }
}
