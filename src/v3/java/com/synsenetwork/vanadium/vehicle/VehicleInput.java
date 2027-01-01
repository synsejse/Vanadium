package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * What the server thread tells a boat's turns, in a slot of its own, so that neither makes the other try again. A turn
 * uses what is there. It waits where the boat would leave the region: nobody has looked for obstacles there.
 *
 * @param impulse   all pushes since the boat got its own turns, added up; {@link VehicleTree#impulse} has the used ones
 * @param region    in which the boat may move
 * @param obstacles the boxes of the entities in the region that the boat collides with, as the host saw them last
 */
record VehicleInput(Vec3 impulse, AABB region, List<AABB> obstacles) {
    static final Kind<VehicleInput> KIND = Kind.inMemory(251, "vehicle input");

    boolean covers(AABB box) {
        return box.minX >= this.region.minX && box.maxX <= this.region.maxX
                && box.minY >= this.region.minY && box.maxY <= this.region.maxY
                && box.minZ >= this.region.minZ && box.maxZ <= this.region.maxZ;
    }
}
