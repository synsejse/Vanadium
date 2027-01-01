package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ServerSpinTest {
    /** When the tick is due that the spinning is armed for. */
    private static final long DUE = 1_000_000_000;

    private final ServerSpin serverSpin = new ServerSpin();

    @Test
    void spinsOneShortSlicePerCallBeforeTheArmedTick() {
        this.serverSpin.arm(DUE);
        long start = System.nanoTime();
        assertTrue(this.serverSpin.spin(DUE, DUE - 45_000_000));
        assertTrue(System.nanoTime() - start < 1_000_000_000);
        assertTrue(this.serverSpin.spin(DUE, DUE), "a due tick needs no spin and no park");
        assertTrue(this.serverSpin.spin(DUE, DUE + 1), "nor does a late one");
    }

    @Test
    void aWaitNoTickArmedNeverSpins() {
        // A paused server keeps waiting between iterations that fire no tick events: each wait is for a later tick.
        this.serverSpin.arm(DUE);
        long paused = DUE + 50_000_000;
        assertFalse(this.serverSpin.spin(paused, paused - 1));

        // Disarmed (no parallel work, lean mode): plain vanilla waiting.
        this.serverSpin.disarm();
        assertFalse(this.serverSpin.isArmed());
        assertFalse(this.serverSpin.spin(DUE, DUE - 1));
    }
}
