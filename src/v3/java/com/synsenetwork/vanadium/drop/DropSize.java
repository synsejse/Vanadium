package com.synsenetwork.vanadium.drop;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** The size of an item, experience orb or falling block, in blocks. */
public record DropSize(float width, float height) {
    /** As {@code EntityDimensions.makeBoundingBox}. */
    public AABB box(Vec3 position) {
        float half = this.width / 2.0F;
        return new AABB(position.x - half, position.y, position.z - half,
                position.x + half, position.y + this.height, position.z + half);
    }
}
