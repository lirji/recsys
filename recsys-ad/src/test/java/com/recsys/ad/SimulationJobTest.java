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
}
