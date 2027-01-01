package com.synsenetwork.vanadium.inventory;

import org.jspecify.annotations.Nullable;

/**
 * What {@link Pickup#stage} has put into a plan. Nothing of it has happened until the plan is applied.
 *
 * @param receipt the answer to a {@link State#STAGED} or {@link State#REPEATED} input; null for the others, and for a
 *                repeated one that is older than {@link PickupReceipts#RETAINED}
 */
public record StagedPickup(State state, @Nullable PickupReceipt receipt) {
    public enum State {
        /** The plan settles the input. */
        STAGED,
        /** It was settled before. The plan changes nothing, and nothing is credited or shown again. */
        REPEATED,
        /** An input before it isn't settled: it comes again after that one. The plan changes nothing. */
        EARLY,
        /** The player, route or inventory it was meant for is gone. The plan changes nothing. */
        STALE
    }

    /** Whether the plan takes the whole drop. Then the caller retires its body in the same plan. */
    public boolean removesDrop() {
        return this.state == State.STAGED && this.receipt != null
                && this.receipt.result() == PickupReceipt.Result.TAKEN;
    }
}
