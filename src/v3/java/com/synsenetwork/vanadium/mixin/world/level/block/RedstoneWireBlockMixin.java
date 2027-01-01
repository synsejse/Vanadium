package com.synsenetwork.vanadium.mixin.world.level.block;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Orientation;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Leaves the power of dust to turns, where vanilla spreads it wire by wire at once. A mod's own dust stays with its
 * block, and so does the order of updates that the redstone experiments promise.
 */
@Mixin(RedstoneWireBlock.class)
public abstract class RedstoneWireBlockMixin {
    @Shadow
    private static boolean useExperimentalEvaluator(Level level) {
        throw new AssertionError();
    }

    @WrapMethod(method = "updatePowerStrength")
    private void vanadium$deferPower(Level level, BlockPos pos, BlockState state, @Nullable Orientation orientation,
                                     boolean shapeUpdateWiresAroundInitialPosition, Operation<Void> original) {
        WorldSimulation simulation = level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        boolean isSupported = (Object) this == Blocks.REDSTONE_WIRE && !useExperimentalEvaluator(level);
        if (simulation == null || !isSupported || !simulation.redstone().defer(pos)) {
            original.call(level, pos, state, orientation, shapeUpdateWiresAroundInitialPosition);
        }
    }
}
