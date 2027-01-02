package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropSize;
import net.minecraft.world.phys.Vec3;

/** Orbs for the tests of this package. */
final class OrbScene {
    static final DropSize SIZE = new DropSize(0.5F, 0.5F);

    private OrbScene() {
    }

    /** An orb that vanilla has ticked so far, with the first turn in slot 1. */
    static OrbState orb(Vec3 position, Vec3 velocity, boolean onGround, int age) {
        return OrbState.adopted(SIZE, new DropPose(position, velocity, onGround, false, 0.0), age, null, 0);
    }

    /** With no limit that a test would meet. */
    static DropRange rangeAround(Vec3 position) {
        return new DropRange(SIZE.box(position).inflate(32.0));
    }
}
