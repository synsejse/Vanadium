package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CpuBudgetTest {
    private static void check(int workers, int backgroundWorkers, int processors, @Nullable Integer cores) {
        assertEquals(new CpuBudget(processors, cores, workers, backgroundWorkers), CpuBudget.of(processors, cores));
    }

    @Test
    void oneWorkerPerPhysicalCore() {
        check(36, 9, 72, 36);
        check(8, 2, 16, 8);
    }

    @Test
    void withoutSmtAQuarterStaysFree() {
        check(27, 6, 36, 36);
        check(6, 1, 8, 8);
    }

    @Test
    void aQuotaLimitsTheWorkers() {
        check(3, 1, 4, 36);
    }

    @Test
    void unknownCoresLeaveAThirdFree() {
        check(48, 12, 72, null);
        check(5, 1, 8, null);
    }

    @Test
    void oneStuckTurnNeverTakesTheOnlyWorker() {
        check(2, 1, 1, 1);
        check(2, 1, 1, null);
        check(2, 1, 2, 1);
    }

    @Test
    void thisMachineHasABudget() {
        CpuBudget budget = CpuBudget.detect();
        assertTrue(budget.workers() >= 2);
        assertTrue(budget.backgroundWorkers() >= 1 && budget.backgroundWorkers() < budget.workers());
    }
}
