package com.synsenetwork.vanadium.tracking;

import it.unimi.dsi.fastutil.HashCommon;

/**
 * In which slots the viewers of one entity are told where it is: once per interval, as vanilla's {@code ServerEntity}
 * does. Entities with the same interval are spread over its slots, also those that were adopted together. It counts
 * slots and not calls, so an owner that missed the slot is due in its next turn.
 *
 * <p>Its owner's turns use it, one at a time.
 */
final class MotionCadence {
    /** In slots. */
    private final int interval;
    private final int phase;

    /** The interval in which it was due last, counted from slot 0. */
    private long last = Long.MIN_VALUE;

    /** @param interval the entity type's, in slots; {@link Integer#MAX_VALUE} for types that have none */
    MotionCadence(int entityId, int interval) {
        if (interval < 1) {
            throw new IllegalArgumentException("an update interval must be at least 1 slot, not " + interval);
        }
        this.interval = interval;
        this.phase = Math.floorMod(HashCommon.mix(entityId), interval);
    }

    /** Whether an interval has begun since the last call that returned true. True for the first call. */
    boolean isDue(long slot) {
        long current = Math.floorDiv(slot + this.phase, this.interval);
        if (current == this.last) {
            return false;
        }
        this.last = current;
        return true;
    }
}
