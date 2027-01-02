package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropSize;
import com.synsenetwork.vanadium.drop.DropTerrain;
import net.minecraft.world.phys.Vec3;

/** A falling block above the floor of a {@link DropTerrain}, in an Overworld's height. */
final class FallScene {
    static final int MIN_Y = -64;
    static final int MAX_Y = 319;

    static final DropSize SIZE = new DropSize(0.98F, 0.98F);

    /** On the floor, where vanilla places it. */
    static final Vec3 LANDED = DropTerrain.LYING;

    /** Of the real blocks, without the tags of any data pack. {@link DropTerrain} has started the registries. */
    static final FallBlocks BLOCKS = blocks();

    private FallScene() {
    }

    private static FallBlocks blocks() {
        DropTerrain.stone();
        return FallBlocks.ofRegisteredBlocks();
    }

    /** One that vanilla has ticked so far, with the first turn in slot 1. */
    static FallState fall(Vec3 position, Vec3 velocity, int time) {
        return FallState.adopted(SIZE, new DropPose(position, velocity, false, false, 0.0), time, 0);
    }

    /** With no limit that a test would meet. */
    static DropRange rangeAround(Vec3 position) {
        return new DropRange(SIZE.box(position).inflate(32.0));
    }
}
