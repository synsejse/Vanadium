package com.synsenetwork.vanadium.runtime;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CpuBudgetTest {
    /** The target machine, with the two properties or null. */
    private static CpuBudget target(@Nullable String workers, @Nullable String backgroundWorkers) {
        return CpuBudget.of(72, 36, workers, backgroundWorkers);
    }

    private static void check(int workers, int backgroundWorkers, int processors, @Nullable Integer cores) {
        assertEquals(new CpuBudget(processors, cores, workers, backgroundWorkers),
                CpuBudget.of(processors, cores, null, null));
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
    void explicitWorkersMayBeFewerOrMoreThanTheCores() {
        assertEquals(new CpuBudget(72, 36, 2, 1), target("2", null));
        assertEquals(new CpuBudget(72, 36, 18, 4), target("18", null));
        assertEquals(new CpuBudget(72, 36, 72, 18), target("72", null));
        assertEquals(new CpuBudget(72, 36, 1_024, 256), target("1024", null));
        assertEquals(new CpuBudget(4, null, 72, 18), CpuBudget.of(4, null, "72", null));
    }

    @Test
    void backgroundWorkersAreSetApart() {
        assertEquals(new CpuBudget(72, 36, 36, 1), target(null, "1"));
        assertEquals(new CpuBudget(72, 36, 36, 35), target(null, "35"));
        assertEquals(new CpuBudget(72, 36, 72, 71), target("72", "71"));
        assertEquals(new CpuBudget(72, 36, 2, 1), target("2", "1"));
    }

    @Test
    void refusesWhatCannotRun() {
        for (String workers : List.of("1", "0", "-1", "1025", "99999999999", "", " 36", "many")) {
            assertThrows(IllegalArgumentException.class, () -> target(workers, null), workers);
        }
        for (String background : List.of("0", "-1", "36", "99999999999", "", "few")) {
            assertThrows(IllegalArgumentException.class, () -> target(null, background), background);
        }
        assertThrows(IllegalArgumentException.class, () -> target("18", "18"));

        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> target("8", "9"));
        assertEquals("-Dvanadium.backgroundWorkers must be an integer in 1..7 here, not '9'", refused.getMessage());
    }

    @Test
    void theDescriptionHasTheActualNumbers() {
        assertEquals("72 workers, up to 12 of them for background work (72 processors, 36 physical cores)",
                target("72", "12").describe());
    }

    @Test
    void thisMachineHasABudget() {
        CpuBudget budget = CpuBudget.detect();
        assertTrue(budget.workers() >= 2);
        assertTrue(budget.backgroundWorkers() >= 1 && budget.backgroundWorkers() < budget.workers());
    }
}
