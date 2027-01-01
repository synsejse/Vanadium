package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.inventory.PickupInput;
import org.jspecify.annotations.Nullable;

/** One touch, on its way from the host to the player's turn and back. */
final class PickupRequest {
    final PublishedDrop drop;
    final PickupInput input;
    final long gameTime;

    /** The host's alone. */
    final PickupProjection projection;

    /** Null if nothing was moved. The turn writes it before it hands the request back. */
    @Nullable PickupTransfer transfer;

    /** Whether it has come back. Host. */
    boolean settled;

    PickupRequest(PublishedDrop drop, PickupInput input, long gameTime, PickupProjection projection) {
        this.drop = drop;
        this.input = input;
        this.gameTime = gameTime;
        this.projection = projection;
    }

    /**
     * Host. Whether it can be finished: its turn is done, and the live drop has had all transfers before this one.
     * Those of another player may come back later although they were published earlier.
     */
    boolean isDue() {
        return this.settled && (this.transfer == null || this.drop.broken
                || this.transfer.dropRevision() == this.drop.revision);
    }
}
