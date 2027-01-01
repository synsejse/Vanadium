package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

/** A hopper that has turns, as the server thread knows it. Server thread. */
final class MirroredHopper {
    final HopperTurn turn;
    final TurnHandle handle;

    /** The hopper itself, its destination and, if there is one, its source. */
    final MirroredContainer[] containers;

    /** The game time at which the level ticked it last. */
    long tickedAt;

    /** The exchange that last looked for its live containers. See {@link HopperMirrors#exchange}. */
    long followedIn;

    /**
     * The game time at which its transfers were last found to wait for more than one exchange could end. Others don't
     * go back through it in that tick. Its own exchange still tries.
     */
    long heldBackAt = Long.MIN_VALUE;

    /** The newest transfer that is in the live containers, or null if none of the published ones is. */
    @Nullable CompletedTransfer installed;

    /** Its turns have ended, and vanilla ticks it. What they published may still have to go. */
    boolean releasing;

    MirroredHopper(HopperTurn turn, TurnHandle handle, MirroredContainer hopper, MirroredContainer destination,
                   @Nullable MirroredContainer source) {
        this.turn = turn;
        this.handle = handle;
        this.containers = source == null ? new MirroredContainer[]{hopper, destination}
                : new MirroredContainer[]{hopper, destination, source};
    }

    MirroredContainer hopper() {
        return this.containers[0];
    }

    /** What its turns have moved and the live containers don't have yet, or null. The oldest. */
    @Nullable CompletedTransfer oldestPending() {
        CompletedTransfers transfers = this.turn.transferSlot().observe().value();
        if (transfers == null) {
            return null;
        }
        int index = transfers.indexAfter(this.installed);
        return index == transfers.size() ? null : transfers.get(index);
    }

    /** Whether one of its transfers that aren't installed is the next change of what the container has. */
    boolean changesNext(MirroredContainer container) {
        CompletedTransfers transfers = this.turn.transferSlot().observe().value();
        if (transfers == null) {
            return false;
        }

        for (int i = transfers.indexAfter(this.installed); i < transfers.size(); i++) {
            for (int j = 0; j < this.containers.length; j++) {
                CompletedTransfer.Change change = transfers.get(i).change(j);
                if (this.containers[j] == container && change != null && change.life() == container.life()
                        && change.revision() == container.revision()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether it moves items between the same places, whichever containers are there. */
    boolean follows(HopperRoute route) {
        return this.containers[1].position() == route.destinationPosition()
                && (this.containers.length == 3) == (route.source() != null);
    }
}
