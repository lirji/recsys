package com.recsys.ad;

import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SimulationJobTest {
    private static SimulationJob.Scenario plan(long budget, SimulationJob.Opportunity... rows) {
        return new SimulationJob.Scenario("plan1", "audience1", "model1", 10, 20, budget, 100, 1, 7, List.of(rows));
    }

    @Test void deterministicReplayHonorsCapAndRemainingFunds() {
        var first = new SimulationJob.Opportunity(10, 1, true, 1, 1, 70, 1);
        var later = new SimulationJob.Opportunity(11, 2, true, 1, 1, 70, 1);
        var input = plan(100, first, first, later);
        var result = SimulationJob.replay(input);
        assertEquals(result, SimulationJob.replay(input));
        assertEquals(1, result.reach());
        assertEquals(1, result.conversions());
        assertEquals(1, result.capped());
        assertEquals(1, result.budgetLimited());
        assertEquals(71, result.simulatedSpendMicros());
        assertEquals(29, result.remainingMicros());
        assertEquals(0, SimulationJob.replay(plan(0, first)).wins());
    }

    @Test void rejectBadInputsAndNeverCountIneligibleOrTiedRows() {
        var tie = new SimulationJob.Opportunity(11, 1, true, .5, .1, 50, 1);
        var excluded = new SimulationJob.Opportunity(10, 2, false, 1, 1, 1, 1);
        assertEquals(0, SimulationJob.replay(plan(100, excluded, tie)).wins());
        assertThrows(PublicErrorException.class, () -> SimulationJob.replay(plan(100, tie, excluded)));
        assertThrows(PublicErrorException.class, () -> SimulationJob.replay(plan(100,
                new SimulationJob.Opportunity(11, 1, true, Double.NaN, 1, 10, 1))));
        assertThrows(PublicErrorException.class, () -> SimulationJob.replay(plan(100,
                new SimulationJob.Opportunity(20, 1, true, .5, 1, 10, 1))));
    }

    @Test void clusterResamplingKeepsRepeatedOpportunitiesTogetherAndClonesCaps() {
        var first = new SimulationJob.Opportunity(10, 1, true, 1, 1, 70, 1);
        var second = new SimulationJob.Opportunity(11, 2, true, 1, 1, 70, 1);
        var scenario = plan(200, first, first, second);
        var distribution = SimulationJob.distribution(scenario);
        assertEquals(distribution, SimulationJob.distribution(scenario));
        assertEquals(2, distribution.units());
        assertEquals(400, distribution.repetitions());
        assertEquals(new SimulationJob.Range(2, 2, 2), distribution.reach());
        assertEquals(new SimulationJob.Range(142, 142, 142), distribution.spendMicros());
        assertEquals(new SimulationJob.Range(71, 71, 71),
                SimulationJob.distribution(plan(100, first, first, second)).spendMicros());
    }

    @Test void heterogeneousSamplesVaryButCannotExceedBudget() {
        var row = new SimulationJob.Opportunity(10, 1, true, 1, 1, 70, 1);
        var excluded = new SimulationJob.Opportunity(11, 2, false, 1, 1, 70, 1);
        var distribution = SimulationJob.distribution(plan(100, row, excluded));
        assertEquals(0, distribution.spendMicros().p025());
        assertEquals(71, distribution.spendMicros().p975());
        assertThrows(PublicErrorException.class, () -> SimulationJob.distribution(plan(100, row, row)));
        assertThrows(PublicErrorException.class, () -> SimulationJob.distribution(plan(100,
                java.util.Collections.nCopies(5001, row).toArray(SimulationJob.Opportunity[]::new))));
    }
}
