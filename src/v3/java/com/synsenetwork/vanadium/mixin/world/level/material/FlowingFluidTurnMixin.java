package com.synsenetwork.vanadium.mixin.world.level.material;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.fluid.FluidRulesAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Leaves the way of water and lava to turns, where vanilla searches the blocks around each flow on the server thread.
 * The rest of a flow stays with vanilla's own methods, which the turns' results go through.
 */
@Mixin(FlowingFluid.class)
public abstract class FlowingFluidTurnMixin implements FluidRulesAccess {
    @Shadow
    protected abstract int getDropOff(LevelReader level);

    @Shadow
    protected abstract int getSlopeFindDistance(LevelReader level);

    @Shadow
    protected abstract boolean canConvertToSource(ServerLevel level);

    @Shadow
    protected abstract int getSpreadDelay(Level level, BlockPos pos, FluidState oldFluidState,
                                          FluidState newFluidState);

    @Shadow
    protected abstract void spreadTo(LevelAccessor level, BlockPos pos, BlockState state, Direction direction,
                                     FluidState target);

    @Override
    public int vanadium$dropOff(ServerLevel level) {
        return this.getDropOff(level);
    }

    @Override
    public int vanadium$slopeFindDistance(ServerLevel level) {
        return this.getSlopeFindDistance(level);
    }

    @Override
    public boolean vanadium$canConvertToSource(ServerLevel level) {
        return this.canConvertToSource(level);
    }

    @Override
    public int vanadium$spreadDelay(ServerLevel level, BlockPos pos, FluidState before, FluidState after) {
        return this.getSpreadDelay(level, pos, before, after);
    }

    @Override
    public void vanadium$spreadTo(ServerLevel level, BlockPos pos, BlockState state, Direction direction,
                                  FluidState target) {
        this.spreadTo(level, pos, state, direction, target);
    }

    @WrapMethod(method = "tick")
    private void vanadium$deferFlow(ServerLevel level, BlockPos pos, BlockState blockState, FluidState fluidState,
                                    Operation<Void> original) {
        WorldSimulation simulation = WorldSimulation.of(level);
        if (simulation == null || !simulation.fluids().defer(pos, (Fluid) (Object) this)) {
            original.call(level, pos, blockState, fluidState);
        }
    }
}
