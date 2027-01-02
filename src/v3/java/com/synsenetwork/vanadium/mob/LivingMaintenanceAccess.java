package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;

/** What {@link MobMaintenance} needs of a living entity that vanilla keeps to itself. Server thread. */
public interface LivingMaintenanceAccess {
    /** Whether the entity remembers nobody who has hurt it, so that {@code LivingEntity.baseTick} forgets nobody. */
    boolean vanadium$isUnharassed();

    /**
     * What {@code LivingEntity.baseTick} does in each tick of an entity whose equipment has no effects: its arm swings
     * on, and it notes where it is.
     *
     * @param block the one that the entity is in
     */
    void vanadium$noteLivingTick(BlockPos block);
}
