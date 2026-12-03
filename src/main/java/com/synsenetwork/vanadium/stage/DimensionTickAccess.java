package com.synsenetwork.vanadium.stage;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelTicks;

/**
 * Phased server-thread entry points on {@code ServerLevel} for {@link ParallelDimensions}.
 * Every method runs on the server thread; only the heavy waves between phases run on the worker pool.
 */
public interface DimensionTickAccess {
    /** Whether this dimension is awake (has players, active tickets, or recent activity). */
    boolean vanadium$isActiveForParallelTick();

    /** World border, weather, sleep wake-up, sky brightness and world time (before scheduled ticks). */
    void vanadium$tickPreScheduled();

    /** Serial fallback for block and fluid scheduled ticks when {@code parallelScheduledTicks} is off. */
    void vanadium$tickScheduledSerial();

    /** Raids, chunk source (spawning, chunk ticks, tracking, unloads), block events, emptyTime and dragon fight. */
    boolean vanadium$tickChunksAndEvents(BooleanSupplier shouldKeepTicking);

    /** Vanilla's per-entity tick body ({@code ServerLevel.tick}'s {@code EntityTickList.forEach} consumer). */
    Consumer<Entity> vanadium$entityTickConsumer();

    /** Entity manager tick, debug synchronizers and random-state GC (after block entities). */
    void vanadium$tickPostBlockEntities();

    LevelTicks<Block> vanadium$blockTicks();

    LevelTicks<Fluid> vanadium$fluidTicks();

    BiConsumer<BlockPos, Block> vanadium$blockTicker();

    BiConsumer<BlockPos, Fluid> vanadium$fluidTicker();
}
