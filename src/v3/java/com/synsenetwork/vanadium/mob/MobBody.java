package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.Vec3;

/**
 * The published state of a mob that has its own turns. Its {@link MobTurn} replaces it once per slot, and the server
 * thread when something else has moved the mob. It isn't saved: the save has the vanilla mob, which follows it.
 *
 * @param impulse    how much of {@link HostInput#impulse} is in the velocity
 * @param landings   how often it has come down on something
 * @param landedFrom how far it fell before the last landing, in blocks
 * @param lastTurn   the slot of its last turn
 * @param handedBack whether vanilla has to go on from this pose, because a turn can't do what comes next
 */
record MobBody(MobTraits traits, MobPose pose, MobIntent intent, Vec3 impulse, int landings, double landedFrom,
               long lastTurn, boolean handedBack) {
    static final Kind<MobBody> KIND = Kind.inMemory(100, "mob body");

    static MobBody adopted(MobTraits traits, MobPose pose, long random, long lastTurn) {
        return new MobBody(traits, pose, MobIntent.none(random), Vec3.ZERO, 0, 0.0, lastTurn, false);
    }

    /** At a pose that something else gave it. It forgets where it was going. */
    MobBody movedTo(MobPose pose, Vec3 impulse) {
        return new MobBody(this.traits, pose, MobIntent.none(this.intent.random()), impulse, this.landings,
                this.landedFrom, this.lastTurn, false);
    }

    MobBody handBack() {
        return new MobBody(this.traits, this.pose, this.intent, this.impulse, this.landings, this.landedFrom,
                this.lastTurn, true);
    }
}
