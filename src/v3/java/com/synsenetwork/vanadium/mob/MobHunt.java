package com.synsenetwork.vanadium.mob;

import org.jspecify.annotations.Nullable;

/**
 * What a hostile body's turns have made of its {@link Prey}. {@link HostileMobs} strikes for a turn that says it
 * reaches the prey, once at most, and only if that is still so in the live world.
 *
 * @param prey      the network ID of whom it hunts, {@link #NOBODY} if nobody
 * @param reaches   whether its last turn was near enough for a hit
 * @param nextRoute the slot from which on it may look for another way because the prey has moved
 * @param aim       of a body with a bow, also while it hunts nobody; null for all others
 */
record MobHunt(int prey, boolean reaches, long nextRoute, @Nullable BowAim aim) {
    /** Network IDs begin at 1. */
    static final int NOBODY = 0;
    static final MobHunt NONE = new MobHunt(NOBODY, false, 0, null);

    boolean isHunting() {
        return this.prey != NOBODY;
    }

    /** The hunt for somebody else, from this slot on. */
    MobHunt on(int prey, boolean reaches, long slot) {
        return new MobHunt(prey, reaches, slot, this.aim == null ? null : this.aim.rest());
    }

    /** What is left without prey. */
    MobHunt end() {
        return this.aim == null ? NONE : NONE.withAim(this.aim.rest());
    }

    MobHunt withReach(boolean reaches) {
        return reaches == this.reaches ? this : new MobHunt(this.prey, reaches, this.nextRoute, this.aim);
    }

    MobHunt withNextRoute(long slot) {
        return new MobHunt(this.prey, this.reaches, slot, this.aim);
    }

    MobHunt withAim(BowAim aim) {
        return new MobHunt(this.prey, this.reaches, this.nextRoute, aim);
    }
}
