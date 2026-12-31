package com.synsenetwork.vanadium.tick;

import java.util.Locale;

/**
 * What idle workers do between ticks that leave slack. Chosen with {@code idleWorkers} in the config, or live with
 * {@code /vanadium set idleWorkers}.
 */
public enum IdleWorkers {
    /**
     * Workers park when a tick ends and wake when the next starts; the server thread spins through its wait for the
     * next tick ({@link ServerSpin}). About one core while ticks run parallel work.
     */
    BALANCED,

    /** Workers and the server thread spin through the gap between ticks: every worker that ran holds a core. */
    HOT,

    /** Nothing spins between ticks: workers park when a tick ends and wake when the next one starts. */
    LEAN;

    /** As the config writes it. */
    @Override
    public String toString() {
        return this.name().toLowerCase(Locale.ROOT);
    }
}
