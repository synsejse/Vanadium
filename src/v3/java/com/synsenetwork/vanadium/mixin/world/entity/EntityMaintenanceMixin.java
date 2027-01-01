package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.mob.EntityMaintenanceAccess;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** Vanilla only offers all of {@code baseTick}, which most ticks of a mob with turns of its own don't need. */
@Mixin(Entity.class)
public abstract class EntityMaintenanceMixin implements EntityMaintenanceAccess {
    /** The bits of vanilla's shared flags for fire, sprinting and swimming, which {@code baseTick} looks after. */
    @Unique
    private static final int VANADIUM$TICKED_FLAGS = 1 | 1 << 3 | 1 << 4;

    @Shadow
    @Final
    protected static EntityDataAccessor<Byte> DATA_SHARED_FLAGS_ID;

    @Shadow
    @Final
    protected SynchedEntityData entityData;

    @Shadow
    @Final
    private EntityFluidInteraction fluidInteraction;

    @Shadow
    protected boolean firstTick;

    @Shadow
    protected int boardingCooldown;

    @Shadow
    protected boolean wasTouchingWater;

    @Shadow
    protected boolean wasEyeInWater;

    @Shadow
    private boolean hasVisualFire;

    @Shadow
    private Vec3 position;

    @Shadow
    private Vec3 lastKnownSpeed;

    @Shadow
    private @Nullable Vec3 lastKnownPosition;

    @Shadow
    private @Nullable BlockState inBlockState;

    @Shadow
    protected abstract void computeSpeed();

    @Override
    public boolean vanadium$isRoutineEntity() {
        return !this.firstTick && this.boardingCooldown <= 0 && !this.hasVisualFire
                && !this.wasTouchingWater && !this.wasEyeInWater
                && (this.entityData.get(DATA_SHARED_FLAGS_ID) & VANADIUM$TICKED_FLAGS) == 0
                && ((EntityFluidInteractionAccessor) this.fluidInteraction).vanadium$fluidTrackers().isEmpty();
    }

    @Override
    public void vanadium$noteEntityTick() {
        // An entity that stands keeps its position object, and would only get another zero.
        if (this.position != this.lastKnownPosition || !this.lastKnownSpeed.equals(Vec3.ZERO)) {
            this.computeSpeed();
        }
        this.inBlockState = null;
    }
}
