package com.synsenetwork.vanadium.mixin.world.level.redstone;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.NotLoadedException;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Vanilla counts a neighbour as done before it reads it. One that is not loaded gets its update later. */
@Mixin(targets = "net.minecraft.world.level.redstone.CollectingNeighborUpdater$MultiNeighborUpdate")
public abstract class MultiNeighborUpdateMixin {
    @Shadow
    private int idx;

    @WrapMethod(method = "runNext")
    private boolean vanadium$keepMissing(Level level, Operation<Boolean> original) {
        int neighbor = this.idx;
        try {
            return original.call(level);
        } catch (NotLoadedException missing) {
            this.idx = neighbor;
            throw missing;
        }
    }
}
