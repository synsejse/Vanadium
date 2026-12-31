package com.synsenetwork.vanadium.compat;

/** The lock that Vanadium's mixins put around Lithium's entity movement tracking. */
public final class LithiumMovementTracking {
    /**
     * Guards per-section waiting lists and per-tracker state, reached by entity ticks of any thread in the flat wave
     * (see {@code EntitySectionMovementTrackingMixin}). Taken after any section stripe; nothing under it takes another
     * Vanadium lock.
     */
    public static final Object LOCK = new Object();

    private LithiumMovementTracking() {
    }
}
