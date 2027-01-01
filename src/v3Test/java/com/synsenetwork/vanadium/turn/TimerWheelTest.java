package com.synsenetwork.vanadium.turn;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TimerWheelTest {
    private static final long TICK = TimerWheel.TICK_NANOS;

    private final TimerWheel wheel = new TimerWheel(128);

    @Test
    void looksAtASlotOnceItsTimeHasCome() {
        assertEquals(TimerWheel.NONE, this.wheel.nextSweep());

        assertEquals(4 * TICK, this.wheel.add(100, 3 * TICK + 1, 0));
        this.wheel.add(3, 10 * TICK, 0);

        assertEquals(4 * TICK, this.wheel.nextSweep());
        assertEquals(List.of(), this.sweep(4 * TICK - 1));
        assertEquals(List.of(100), this.sweep(4 * TICK));
        assertEquals(10 * TICK, this.wheel.nextSweep());
        assertEquals(List.of(3), this.sweep(12 * TICK));
        assertEquals(TimerWheel.NONE, this.wheel.nextSweep());
    }

    /** A time that is over is due now, and one that is too far away is looked at on the way. */
    @Test
    void keepsEntriesWithinItsReach() {
        long now = 1000 * TICK;
        assertEquals(now, this.wheel.add(1, 5 * TICK, now));
        assertEquals(List.of(1), this.sweep(now));

        long lookedAt = this.wheel.add(2, TimerWheel.NONE, now);
        assertEquals(now + TimerWheel.HORIZON_TICKS * TICK, lookedAt);
        assertEquals(lookedAt, this.wheel.nextSweep());
        assertEquals(List.of(2), this.sweep(lookedAt));
    }

    /** A thread may read the time, and add its entry only after others have swept that tick. */
    @Test
    void findsAnEntryThatCameLate() {
        this.sweep(1000 * TICK);

        this.wheel.add(5, 998 * TICK, 997 * TICK);

        assertTrue(this.wheel.nextSweep() <= 1000 * TICK);
        assertEquals(List.of(5), this.sweep(1000 * TICK));
    }

    /** Nobody sweeps an idle wheel, so its buckets have come around many times when the next entry arrives. */
    @Test
    void neverAnnouncesAnEntryTooLateAfterAnIdleTime() {
        for (long idle = 1; idle < 400; idle++) {
            TimerWheel idleWheel = new TimerWheel(64);
            long due = idleWheel.add(9, (idle + 50) * TICK, idle * TICK);

            assertTrue(idleWheel.nextSweep() <= due, "after " + idle + " ticks");
        }
    }

    @Test
    void aLateAdditionDoesNotWaitForAnotherRevolution() {
        this.sweep(1000 * TICK);
        this.wheel.add(5, 930 * TICK, 900 * TICK);

        assertTrue(this.wheel.nextSweep() <= 1000 * TICK);
        assertEquals(List.of(5), this.sweep(1000 * TICK));
    }

    @Test
    void anEntryAddedBackWhileSweepingStays() {
        this.wheel.add(8, 2 * TICK, 0);

        this.wheel.sweep(2 * TICK, slot -> this.wheel.add(slot, 2 * TICK, 2 * TICK));

        assertEquals(List.of(8), this.sweep(2 * TICK));
        assertEquals(List.of(), this.sweep(2 * TICK));
    }

    private List<Integer> sweep(long now) {
        List<Integer> slots = new ArrayList<>();
        this.wheel.sweep(now, slots::add);
        return slots;
    }
}
