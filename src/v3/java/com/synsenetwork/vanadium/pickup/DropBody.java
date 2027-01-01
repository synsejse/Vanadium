package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.world.phys.AABB;

import java.util.UUID;

/**
 * Where an item on the ground was when it was touched.
 *
 * @param box in block coordinates
 */
record DropBody(AABB box) {
    private static final Kind<DropBody> KIND = Kind.inMemory(211, "drop body");

    static SlotKey<DropBody> key(int dimension, UUID entity) {
        return new SlotKey<>(dimension, KIND, entity.getMostSignificantBits(), entity.getLeastSignificantBits());
    }
}
