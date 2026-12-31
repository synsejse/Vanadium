package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ServerSpinTest {
    private static final long WINDOW_NANOS = 5_000_000;

    /** How long the server would park. */
    private static final long PARK_NANOS = 30_000_000;

    /** When the tick is due that the spinning is armed for. */
    private static final long DUE = 1_000_000_000;

    private final ServerSpin serverSpin = new ServerSpin();

    @Test
    void spinsOnlyInTheWindowBeforeTheArmedTick() {
        this.serverSpin.arm(DUE, WINDOW_NANOS);
        // Far from the tick: park, but only until the window opens.
        assertFalse(this.serverSpin.spin(DUE, DUE - WINDOW_NANOS - 1));
        assertEquals(PARK_NANOS - WINDOW_NANOS, this.serverSpin.parkNanos(DUE, PARK_NANOS));
        assertEquals(0, this.serverSpin.parkNanos(DUE, WINDOW_NANOS - 1));

        // Inside the window: one short slice per call, then back to the task loop.
        long start = System.nanoTime();
        assertTrue(this.serverSpin.spin(DUE, DUE - 10_000));
        assertTrue(System.nanoTime() - start < 1_000_000_000);
        assertTrue(this.serverSpin.spin(DUE, DUE), "a due tick needs no spin and no park");
    }

    @Test
    void aWaitNoTickArmedNeverSpins() {
        // A paused server keeps waiting between iterations that fire no tick events: each wait is for a later tick.
        this.serverSpin.arm(DUE, WINDOW_NANOS);
        long paused = DUE + 50_000_000;
        assertFalse(this.serverSpin.spin(paused, paused - 1));
        assertEquals(PARK_NANOS, this.serverSpin.parkNanos(paused, PARK_NANOS));

        // Disarmed (no parallel work, lean mode, server stopped): plain vanilla waiting.
        this.serverSpin.arm(DUE, 0);
        assertFalse(this.serverSpin.spin(DUE, DUE - 1));
        assertEquals(PARK_NANOS, this.serverSpin.parkNanos(DUE, PARK_NANOS));
        this.serverSpin.arm(DUE, WINDOW_NANOS);
        this.serverSpin.arm(DUE, 0);
        assertFalse(this.serverSpin.spin(DUE, DUE - 1));
        assertEquals(0, this.serverSpin.armedWindowNanos());
    }

    @Test
    void aWholeGapWindowNeverParks() {
        this.serverSpin.arm(DUE, Long.MAX_VALUE);
        assertTrue(this.serverSpin.spin(DUE, DUE - 40_000));
        assertEquals(0, this.serverSpin.parkNanos(DUE, 45_000_000));
    }
}
