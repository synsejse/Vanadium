package com.synsenetwork.vanadium.mixin.world.entity;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** What an entity keeps of its last moves for the next tick, which is out of date once turns have moved it. */
@Mixin(Entity.class)
public interface EntityMovementsAccessor {
    /** Along which an item at rest has vanilla look for blocks again. The entity's own list. */
    @Accessor("finalMovementsThisTick")
    List<?> vanadium$finalMovements();

    /** By how much a cobweb or the like slows the next move down, or zero for not at all. */
    @Accessor("stuckSpeedMultiplier")
    Vec3 vanadium$stuckSpeedMultiplier();
}
