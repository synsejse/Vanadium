package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;

import java.util.Optional;

/** Lets an entity stand on a block that {@link DryLand} has found, without vanilla's search for it. Server thread. */
public interface SupportAccess {
    /**
     * What {@code Entity.setOnGroundWithMovement} leaves behind when it finds a block under an entity on the ground.
     *
     * @param support             the block that holds the entity, which is there
     * @param horizontalCollision whether something stopped the entity sideways
     */
    void vanadium$standOn(Optional<BlockPos> support, boolean horizontalCollision);
}
