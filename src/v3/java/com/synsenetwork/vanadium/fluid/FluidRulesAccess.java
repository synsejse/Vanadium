package com.synsenetwork.vanadium.fluid;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/** What {@link LiveFluids} uses of vanilla's {@code FlowingFluid}. Server thread. */
public interface FluidRulesAccess {
    /** What the fluid loses with each block to the side. */
    int vanadium$dropOff(ServerLevel level);

    /** How many blocks from its first step the fluid looks for a way down. */
    int vanadium$slopeFindDistance(ServerLevel level);

    /** Whether two sources make a third one between them. */
    boolean vanadium$canConvertToSource(ServerLevel level);

    /** In ticks. Lava draws a random number for it. */
    int vanadium$spreadDelay(ServerLevel level, BlockPos pos, FluidState before, FluidState after);

    /** Vanilla's whole step into a block: drops, sounds, waterlogging and the stone that lava makes of water. */
    void vanadium$spreadTo(ServerLevel level, BlockPos pos, BlockState state, Direction direction, FluidState target);
}
