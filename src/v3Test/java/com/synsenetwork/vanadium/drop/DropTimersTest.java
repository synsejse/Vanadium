package com.synsenetwork.vanadium.drop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DropTimersTest {
    @Test
    void anItemGetsOlderAndCanSoonBeTaken() {
        assertEquals(new DropTimers(6, 9), new DropTimers(5, 10).advance());
        assertEquals(new DropTimers(7, 0), new DropTimers(6, 1).advance());
        assertEquals(new DropTimers(8, 0), new DropTimers(7, 0).advance());
    }

    /** As {@code setExtendedLifetime} and a merge leave it. */
    @Test
    void aNegativeAgeCountsUp() {
        assertEquals(new DropTimers(-5999, 0), new DropTimers(-6000, 0).advance());
    }

    @Test
    void timersThatStandStillDoSoByThemselves() {
        assertEquals(new DropTimers(DropTimers.ENDLESS, 3), new DropTimers(DropTimers.ENDLESS, 4).advance());
        assertEquals(new DropTimers(5, DropTimers.NEVER_PICKED_UP),
                new DropTimers(4, DropTimers.NEVER_PICKED_UP).advance());

        DropTimers still = new DropTimers(DropTimers.ENDLESS, DropTimers.NEVER_PICKED_UP);
        assertSame(still, still.advance());
    }

    @Test
    void onlyTheLastTickEndsAnItem() {
        DropTimers last = new DropTimers(DropTimers.LIFETIME - 1, 0);
        assertFalse(last.isExpired());
        assertTrue(last.advance().isExpired());
        assertFalse(new DropTimers(DropTimers.ENDLESS, 0).isExpired());
    }
}
