package com.synsenetwork.vanadium.integration;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

/** The ticking part of a block entity, without a block or anything else of one. */
final class TestTicker implements TickingBlockEntity {
    private final BlockPos pos;
    private final Runnable onTick;

    /** How often it has ticked. */
    private int ticks;
    private boolean isRemoved;

    TestTicker(BlockPos pos, Runnable onTick) {
        this.pos = pos;
        this.onTick = onTick;
    }

    int ticks() {
        return this.ticks;
    }

    /** From now on the level drops it. */
    void remove() {
        this.isRemoved = true;
    }

    @Override
    public void tick() {
        this.ticks++;
        this.onTick.run();
    }

    @Override
    public boolean isRemoved() {
        return this.isRemoved;
    }

    @Override
    public BlockPos getPos() {
        return this.pos;
    }

    @Override
    public String getType() {
        return "vanadium:test_ticker";
    }
}
