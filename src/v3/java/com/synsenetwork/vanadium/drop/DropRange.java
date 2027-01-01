package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.AABB;

/**
 * Where an item's turns may move it: the server thread has seen no boat or other solid entity there. It is in a slot of
 * its own, so that neither side makes the other try again.
 *
 * @param region in block coordinates
 */
record DropRange(AABB region) {
    static final Kind<DropRange> KIND = Kind.inMemory(261, "drop range");

    boolean covers(AABB box) {
        return box.minX >= this.region.minX && box.maxX <= this.region.maxX
                && box.minY >= this.region.minY && box.maxY <= this.region.maxY
                && box.minZ >= this.region.minZ && box.maxZ <= this.region.maxZ;
    }
}
