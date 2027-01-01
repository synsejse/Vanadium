package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.publication.Kind;
import org.jspecify.annotations.Nullable;

/**
 * The published state of an item that has turns of its own. Only its {@link DropTurn} replaces it, once per slot.
 * Motion and timers are in one value, so nobody sees an item that has moved without getting older. What lies there
 * isn't in it: the stack is the vanilla item's alone, and so is the save.
 *
 * @param landings   how often it has come to the ground since it got its own turns
 * @param landedFrom how far it fell before the last landing, in blocks
 * @param ticks      vanilla's {@code tickCount} plus the entity id, by which vanilla spreads the moves of items at rest
 * @param evidence   about the blocks around the pose, or null if the server thread has to look at them
 * @param lastTurn   the slot of its last turn
 * @param handedBack whether vanilla has to go on from here, because a turn can't do what comes next
 */
record DropState(DropSize size, DropPose pose, DropTimers timers, int landings, double landedFrom, int ticks,
                 @Nullable DropEvidence evidence, long lastTurn, boolean handedBack) {
    static final Kind<DropState> KIND = Kind.inMemory(260, "drop state");

    /** Of an item that vanilla has ticked so far. */
    static DropState adopted(DropSize size, DropPose pose, DropTimers timers, int ticks, long lastTurn) {
        return new DropState(size, pose, timers, 0, 0.0, ticks, null, lastTurn, false);
    }

    DropState handBack() {
        return new DropState(this.size, this.pose, this.timers, this.landings, this.landedFrom, this.ticks,
                this.evidence, this.lastTurn, true);
    }

    /** Whether it gets no other turn: vanilla has to go on, or the server thread has to remove the item. */
    boolean isOver() {
        return this.handedBack || this.timers.isExpired();
    }
}
