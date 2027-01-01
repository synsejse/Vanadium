package com.synsenetwork.vanadium.inventory;

import org.jspecify.annotations.Nullable;

/**
 * How a {@link PickupInput} was settled, for good.
 *
 * @param moved what the player got, to be credited and shown to clients; null for nothing
 */
public record PickupReceipt(long sequence, Result result, @Nullable HeldStack moved) {
    public enum Result {
        /** The drop is gone with it. */
        TAKEN,
        /** The rest stays on the ground, in the same life. */
        PARTLY_TAKEN,
        NO_ROOM,
        /** Out of reach, too early, somebody else's, or the player can't pick up anything. */
        NOT_ALLOWED,
        /** Somebody else had it, or another drop is there. */
        GONE
    }
}
