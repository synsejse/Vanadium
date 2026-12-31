package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Items lying in hoppers take turns after the wave. */
@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityMixin {
    @Shadow
    private boolean isOnCooldown() {
        throw new AssertionError();
    }

    /**
     * An item lying in a hopper has it move items in the item's own tick: one out into the next container, then the
     * item itself in. Several items can lie there, and several hoppers can lead into one container, so they take turns.
     */
    @WrapMethod(method = "entityInside")
    private static void vanadium$moveInTurn(Level level, BlockPos pos, BlockState state, Entity entity,
                                            HopperBlockEntity hopper, Operation<Void> original) {
        if (!(entity instanceof ItemEntity) || ((HopperBlockEntityMixin) (Object) hopper).isOnCooldown()) {
            return;
        }

        CurrentWave.runAfterParallelWave(() -> {
            if (!entity.isRemoved() && !hopper.isRemoved()) {
                original.call(level, hopper.getBlockPos(), hopper.getBlockState(), entity, hopper);
            }
        });
    }
}
