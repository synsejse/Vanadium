package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropSize;
import com.synsenetwork.vanadium.publication.Kind;

/**
 * The published state of a falling block that has turns of its own. Only its {@link FallTurn} replaces it, once per
 * slot. It is always in the air. Which block it is and whether it drops as an item isn't in it: both are the vanilla
 * entity's alone, and so is the save.
 *
 * @param time       vanilla's, in ticks since it began to fall. Each turn adds one, so it also tells two states of the
 *                   same turns apart
 * @param lastTurn   the slot of its last turn
 * @param handedBack whether vanilla has to go on from here, because a turn can't do what comes next
 */
record FallState(DropSize size, DropPose pose, int time, long lastTurn, boolean handedBack) {
    static final Kind<FallState> KIND = Kind.inMemory(263, "fall state");

    /** Of a block that vanilla has ticked so far. */
    static FallState adopted(DropSize size, DropPose pose, int time, long lastTurn) {
        return new FallState(size, pose, time, lastTurn, false);
    }

    FallState handBack() {
        return new FallState(this.size, this.pose, this.time, this.lastTurn, true);
    }
}
