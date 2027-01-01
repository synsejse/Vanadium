package com.synsenetwork.vanadium.due;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;

/**
 * The scheduled ticks of one level's blocks and fluids: repeaters, observers, water and whatever else asks to be
 * ticked later. Turns put them in order for each chunk, and the server thread runs them where vanilla does.
 *
 * <p>One per level, which closes it. Server thread, except for the counts.
 */
public final class DueTurns implements AutoCloseable {
    private final DueTicks<Block> blocks;
    private final DueTicks<Fluid> fluids;

    public DueTurns(VanadiumServer server, ServerLevel level) {
        this.blocks = new DueTicks<>(level.getBlockTicks(), server.turns());
        this.fluids = new DueTicks<>(level.getFluidTicks(), server.turns());
    }

    /** Any thread. */
    public DueProgress blocks() {
        return this.blocks.progress();
    }

    /** Any thread. */
    public DueProgress fluids() {
        return this.fluids.progress();
    }

    /** At the end of each tick of the level, also while the game is frozen. */
    public void endTick() {
        this.blocks.endTick();
        this.fluids.endTick();
    }

    /** When the level goes, before it is saved. Every tick that has not run is vanilla's again afterwards. */
    @Override
    public void close() {
        this.blocks.close();
        this.fluids.close();
    }
}
