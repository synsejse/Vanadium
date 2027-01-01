package com.synsenetwork.vanadium.mixin.world.entity.projectile.arrow;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.projectile.ArrowAccess;
import com.synsenetwork.vanadium.projectile.FlightStep;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla searches for the block in an arrow's way on the server thread. Here a turn may have done that already. */
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowMixin implements ArrowAccess {
    @Unique
    private @Nullable FlightStep vanadium$step;

    @Shadow
    protected abstract boolean isInGround();

    @Override
    public boolean vanadium$isInGround() {
        return this.isInGround();
    }

    @Override
    public void vanadium$setStep(@Nullable FlightStep step) {
        this.vanadium$step = step;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;clipIncludingBorder("
                    + "Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;"))
    private BlockHitResult vanadium$takePath(Level level, ClipContext context, Operation<BlockHitResult> original) {
        FlightStep step = this.vanadium$step;
        BlockHitResult hit = step == null ? null : step.hitFor(context, level.getWorldBorder());
        return hit == null ? original.call(level, context) : hit;
    }
}
