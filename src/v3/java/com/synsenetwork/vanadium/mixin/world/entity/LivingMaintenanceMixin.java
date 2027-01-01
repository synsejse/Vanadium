package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.mob.LivingMaintenanceAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Vanilla only offers all of {@code baseTick}, which most ticks of a mob with turns of its own don't need. */
@Mixin(LivingEntity.class)
public abstract class LivingMaintenanceMixin implements LivingMaintenanceAccess {
    @Shadow
    @Final
    private LivingEntity.SwingState swingState;

    @Shadow
    protected int lastHurtByPlayerMemoryTime;

    @Shadow
    protected @Nullable EntityReference<Player> lastHurtByPlayer;

    @Shadow
    private @Nullable EntityReference<LivingEntity> lastHurtByMob;

    @Shadow
    private BlockPos lastPos;

    @Override
    public boolean vanadium$isUnharassed() {
        return this.lastHurtByPlayerMemoryTime <= 0 && this.lastHurtByPlayer == null && this.lastHurtByMob == null;
    }

    /** Vanilla runs the enchantments of the equipment in every new block. There is none here. */
    @Override
    public void vanadium$noteLivingTick(BlockPos block) {
        this.swingState.tick();
        if (this.lastPos != block) {
            this.lastPos = block;
        }
    }
}
