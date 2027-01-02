package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.drop.DropEvidence;
import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropSize;
import com.synsenetwork.vanadium.publication.Kind;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * The published state of an orb that has turns of its own. Only its {@link OrbTurn} replaces it, once per slot. What
 * the orb is worth and how many it stands for isn't in it: both are the vanilla orb's alone, and so is the save.
 *
 * @param age        in ticks. Each turn adds one, so it also tells two states of the same turns apart
 * @param followed   the player that attracts the orb, or null
 * @param resting    whether it lies still, and goes on doing so until a player or a block changes that
 * @param landings   how often it has come to the ground since it got its own turns
 * @param landedFrom how far it fell before the last landing, in blocks
 * @param evidence   about the blocks around the pose, or null if the server thread has to look at them
 * @param lastTurn   the slot of its last turn
 * @param handedBack whether vanilla has to go on from here, because a turn can't do what comes next
 */
record OrbState(DropSize size, DropPose pose, int age, @Nullable UUID followed, boolean resting, int landings,
                double landedFrom, @Nullable DropEvidence evidence, long lastTurn, boolean handedBack) {
    static final Kind<OrbState> KIND = Kind.inMemory(262, "orb state");

    /** The age at which vanilla removes an orb, in ticks. */
    static final int LIFETIME = 6000;

    /** Of an orb that vanilla has ticked so far. */
    static OrbState adopted(DropSize size, DropPose pose, int age, @Nullable UUID followed, long lastTurn) {
        return new OrbState(size, pose, age, followed, false, 0, 0.0, null, lastTurn, false);
    }

    OrbState handBack() {
        return new OrbState(this.size, this.pose, this.age, this.followed, this.resting, this.landings,
                this.landedFrom, this.evidence, this.lastTurn, true);
    }

    /** Whether it gets no other turn: vanilla has to go on, or the server thread has to remove the orb. */
    boolean isOver() {
        return this.handedBack || this.age >= LIFETIME;
    }
}
