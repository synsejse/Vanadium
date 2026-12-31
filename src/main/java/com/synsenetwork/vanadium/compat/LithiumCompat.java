package com.synsenetwork.vanadium.compat;

/** What Vanadium's mixins of Lithium's code share. */
public final class LithiumCompat {
    /**
     * Guards Lithium's entity movement tracking: per-section waiting lists and per-tracker state, reached by entity
     * ticks of any thread in the flat wave (see {@code EntitySectionMovementTrackingMixin}). Taken after any section
     * stripe; nothing under it takes another Vanadium lock.
     */
    public static final Object MOVEMENT_TRACKING = new Object();

    private LithiumCompat() {
    }
}
