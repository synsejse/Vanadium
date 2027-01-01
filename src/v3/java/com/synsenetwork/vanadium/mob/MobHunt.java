package com.synsenetwork.vanadium.mob;

/**
 * What a hostile body's turns have made of its {@link Prey}. {@link HostileMobs} strikes for a turn that says it
 * reaches the prey, once at most, and only if that is still so in the live world.
 *
 * @param prey      the network ID of whom it hunts, {@link #NOBODY} if nobody
 * @param reaches   whether its last turn was near enough for a hit
 * @param nextRoute the slot from which on it may look for another way because the prey has moved
 */
record MobHunt(int prey, boolean reaches, long nextRoute) {
    /** Network IDs begin at 1. */
    static final int NOBODY = 0;
    static final MobHunt NONE = new MobHunt(NOBODY, false, 0);

    boolean isHunting() {
        return this.prey != NOBODY;
    }

    MobHunt withReach(boolean reaches) {
        return reaches == this.reaches ? this : new MobHunt(this.prey, reaches, this.nextRoute);
    }

    MobHunt withNextRoute(long slot) {
        return new MobHunt(this.prey, this.reaches, slot);
    }
}
