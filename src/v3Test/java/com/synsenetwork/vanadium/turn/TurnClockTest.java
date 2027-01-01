package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TurnClockTest {
    /** Just before {@link System#nanoTime} overflows, which it may do at any time. */
    private static final long START = Long.MAX_VALUE - 120;

    @Test
    void derivesTheSlotFromTheTimeAlone() {
        TurnClock clock = new TurnClock(7, 50, START);

        assertEquals(7, clock.slot(START));
        assertEquals(7, clock.slot(START + 49));
        assertEquals(8, clock.slot(START + 50));
        assertEquals(27, clock.slot(START + 1000));
        assertEquals(7, clock.slot(START - 1), "a time read before the clock began");

        assertEquals(30, clock.nanosUntil(8, START + 20));
        assertEquals(0, clock.nanosUntil(8, START + 50));
        assertEquals(TurnClock.NEVER, clock.nanosUntil(Long.MAX_VALUE, START));
    }

    @Test
    void aNewRateKeepsTheSlotAndThePartOfItThatIsOver() {
        TurnClock clock = new TurnClock(0, 100, START);

        clock.setNanosPerSlot(10, START + 250);

        assertEquals(2, clock.slot(START + 250));
        assertEquals(5, clock.nanosUntil(3, START + 250));
        assertEquals(3, clock.slot(START + 255));
    }

    @Test
    void aFrozenClockGoesOnWhereItStopped() {
        TurnClock clock = new TurnClock(0, 100, START);

        clock.freeze(START + 130);
        assertEquals(1, clock.slot(START + 5000));
        assertEquals(0, clock.nanosUntil(1, START + 5000));
        assertEquals(TurnClock.NEVER, clock.nanosUntil(2, START + 5000));

        clock.resume(START + 5000);
        assertEquals(1, clock.slot(START + 5069));
        assertEquals(2, clock.slot(START + 5070));
    }

    /** Each change starts from the one before it, and keeps what it is not about. */
    @Test
    void changesOfTheRateAndFreezesDoNotUndoEachOther() throws InterruptedException {
        for (int round = 0; round < 2000; round++) {
            TurnClock clock = new TurnClock(0, 100, START);
            Thread freezer = Thread.ofPlatform().daemon().start(() -> clock.freeze(START));
            clock.setNanosPerSlot(10, START);
            assertTrue(freezer.join(Duration.ofSeconds(10)), "the clock did not freeze");

            assertTrue(clock.isFrozen());
            clock.resume(START);
            assertEquals(10, clock.nanosUntil(1, START));
        }
    }

    @Test
    void aSlotHasALength() {
        assertThrows(IllegalArgumentException.class, () -> new TurnClock(0, 0));
    }
}
