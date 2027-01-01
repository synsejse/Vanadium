package com.synsenetwork.vanadium.fluid;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/** What {@link FluidTurns} needs of a live level, so that it can be tested without one. Server thread. */
interface FlowHost {
    /** As they are now. */
    FlowRules rules();

    /** The tags of blocks have changed. */
    void reloadMaterials();

    /** The block as it is, or null if its chunk isn't loaded. Never waits for one. */
    @Nullable BlockState state(BlockPos pos);

    /** Lets go of the chunks that {@link #state} has looked into, before any can go. */
    void forgetChunks();

    /** Whether scheduled ticks may run in the chunk at a packed position. */
    boolean isTicking(long chunk);

    /** Whether the chunks that a flow can look into, and change something beside, are loaded. */
    boolean isSurrounded(BlockPos pos);

    /** Gives a flow's own block another level and schedules its next tick, or dries it up. */
    void change(BlockPos pos, BlockState before, FluidState after);

    /** Lets the fluid into the block, with everything that Minecraft does then. */
    void spread(BlockPos pos, BlockState before, Direction direction, FluidState fluid);

    /** Lets Minecraft run the whole tick at once, if the fluid is still there. */
    void tick(BlockPos pos, Fluid type);

    /** The game time of the level. */
    long gameTime();

    /** From now on, whoever clears or copies scheduled ticks reaches the flows in there. Null if there are none. */
    void connect(@Nullable FluidTurns flows);

    /** Gives the tick back to Minecraft's queue. Also while the chunk unloads. */
    void schedule(BlockPos pos, Fluid type);
}
