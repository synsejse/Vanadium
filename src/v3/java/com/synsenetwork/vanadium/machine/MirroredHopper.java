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

    /** Whether it moves items between the same places, whichever containers are there. */
    boolean follows(HopperRoute route) {
        return this.containers[1].position() == route.destinationPosition()
                && (this.containers.length == 3) == (route.source() != null);
    }
}
