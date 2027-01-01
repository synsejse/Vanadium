package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.mob.SupportAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Optional;

/** Vanilla only sets what an entity stands on together with a search of all blocks around its feet. */
@Mixin(Entity.class)
public abstract class EntitySupportMixin implements SupportAccess {
    @Shadow
    private boolean onGround;

    @Shadow
    public boolean horizontalCollision;

    @Shadow
    public Optional<BlockPos> mainSupportingBlockPos;

    @Shadow
    private boolean onGroundNoBlocks;

    @Override
    public void vanadium$standOn(Optional<BlockPos> support, boolean horizontalCollision) {
        this.onGround = true;
        this.horizontalCollision = horizontalCollision;
        this.mainSupportingBlockPos = support;
        this.onGroundNoBlocks = false;
    }
}
