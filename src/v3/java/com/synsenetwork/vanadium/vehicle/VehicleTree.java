package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * The published state of a boat that has turns of its own, with everybody in it: one owner for all of them. Its
 * {@link VehicleTurn} replaces it once per slot, and the server thread when something else has moved the boat. Who
 * rides it never changes: a boat that somebody gets on or off begins another life. It isn't saved: the save has the
 * vanilla entities, which follow it.
 *
 * @param riders     in the order of their seats
 * @param seats      of the riders at this pose
 * @param impulse    how much of {@link VehicleInput#impulse} is in the velocity
 * @param lastTurn   the slot of its last turn
 * @param handedBack whether vanilla has to go on from this pose, because a turn can't do what comes next
 */
record VehicleTree(BoatTraits traits, List<Rider> riders, BoatPose pose, List<RiderSeat> seats, Vec3 impulse,
                   long lastTurn, boolean handedBack) {
    static final Kind<VehicleTree> KIND = Kind.inMemory(250, "vehicle tree");

    /** @param riders which the tree keeps, and nobody may change */
    static VehicleTree adopted(BoatTraits traits, List<Rider> riders, BoatPose pose, long lastTurn) {
        return new VehicleTree(traits, riders, pose, seats(traits, riders, pose), Vec3.ZERO, lastTurn, false);
    }

    /** After the turn of a slot. */
    VehicleTree advanced(BoatPose pose, Vec3 impulse, long slot) {
        return new VehicleTree(this.traits, this.riders, pose, seats(this.traits, this.riders, pose), impulse, slot,
                false);
    }

    /** At a pose that something else gave the boat. It gets no second turn in the same slot for that. */
    VehicleTree movedTo(BoatPose pose, Vec3 impulse) {
        return this.advanced(pose, impulse, this.lastTurn);
    }

    VehicleTree handBack() {
        return new VehicleTree(this.traits, this.riders, this.pose, this.seats, this.impulse, this.lastTurn, true);
    }

    private static List<RiderSeat> seats(BoatTraits traits, List<Rider> riders, BoatPose pose) {
        return RiderSeat.arrange(traits, riders, pose.position(), pose.yRot());
    }
}
