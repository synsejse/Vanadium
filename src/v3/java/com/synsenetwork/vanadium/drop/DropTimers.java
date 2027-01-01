package com.synsenetwork.vanadium.drop;

/**
 * What vanilla counts in each tick of an item.
 *
 * @param age         in ticks, or {@link #ENDLESS} for an item that never goes
 * @param pickupDelay in ticks until players can take it, or {@link #NEVER_PICKED_UP}
 */
record DropTimers(int age, int pickupDelay) {
    /** Vanilla's ages and delays that stand still. */
    static final int ENDLESS = -32768;
    static final int NEVER_PICKED_UP = 32767;

    /** The age at which vanilla removes an item, in ticks. */
    static final int LIFETIME = 6000;

    /** After one more tick. */
    DropTimers advance() {
        int nextAge = this.age == ENDLESS ? ENDLESS : this.age + 1;
        boolean counts = this.pickupDelay > 0 && this.pickupDelay != NEVER_PICKED_UP;
        int nextDelay = counts ? this.pickupDelay - 1 : this.pickupDelay;
        return nextAge == this.age && nextDelay == this.pickupDelay ? this : new DropTimers(nextAge, nextDelay);
    }

    boolean isExpired() {
        return this.age >= LIFETIME;
    }
}
