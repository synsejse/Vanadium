package com.synsenetwork.vanadium.stage;

import com.google.common.collect.Lists;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.Turns;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.SleepStatus;
import net.minecraft.util.Util;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.world.clock.ClockTimeMarkers;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The levels' part of a server tick, for all of them together: every step runs once, for every level, and ends before
 * the next one starts. The steps are those of vanilla's {@code ServerLevel.tick}, in its order; vanilla ticks one level
 * after the other instead, which would gather the workers several times per level.
 *
 * <p>A frame has a limited time ({@code carryOver}), of which each stage gets its part ({@link #timeFor}). Work that
 * can wait and does not fit in is left for the next frame, which begins with it: mobs, block entities, chunk ticks and
 * spawning take turns, scheduled ticks stay queued in their order. Players always tick, so a load that would slow the
 * whole server down slows down only what makes it.
 *
 * <p>One per server, on its thread. With Vanadium disabled vanilla's own loop runs and this keeps no state
 * ({@link #stop}).
 */
public final class Frame {
    /**
     * The share of a tick kept free after the frame, for tracking and sending what happened, and for what the server
     * does while it waits: player input, chunk loading and saving.
     */
    private static final double AFTER_FRAME = 0.3;

    /** Block entities that tick however little time there is. */
    private static final int LEAST_BLOCK_ENTITIES = 500;

    /**
     * A stage's part of the frame: when it should be over, as a share of the frame, and the time it gets even if
     * earlier stages used it up. What a stage does not need is left to those after it.
     */
    public enum Part {
        BLOCK_TICKS(0.15, 1_000_000),
        FLUID_TICKS(0.30, 1_000_000),
        SPAWNING(0.40, 1_000_000),
        CHUNK_TICKS(0.50, 1_000_000),
        ENTITIES(0.90, 8_000_000),
        BLOCK_ENTITIES(1.0, 3_000_000);

        private final double end;
        private final long leastNanos;

        Part(double end, long leastNanos) {
            this.end = end;
            this.leastNanos = leastNanos;
        }
    }

    private final MinecraftServer server;
    private final TickScheduler scheduler;
    private final ScheduledTickStage scheduledTicks;
    private final EntityStage entities;

    /** What every level's {@link BlockEntityStage} queues. */
    private final RegionGrid blockEntities = new RegionGrid(Stage.BLOCK_ENTITY);
    private final Turns blockEntityTurns = new Turns(LEAST_BLOCK_ENTITIES);

    /** The running frame's time, in {@link System#nanoTime}; without a limit it ends at {@link Long#MAX_VALUE}. */
    private long begins;
    private long ends = Long.MAX_VALUE;

    /** Which level goes first where they do not share a wave. The first has the most time. */
    private int turn;

    public Frame(MinecraftServer server, TickScheduler scheduler, Interactions interactions) {
        this.server = server;
        this.scheduler = scheduler;
        this.scheduledTicks = new ScheduledTickStage(scheduler);
        this.entities = new EntityStage(server, scheduler, interactions);
    }

    public EntityStage entities() {
        return this.entities;
    }

    public RegionGrid blockEntities() {
        return this.blockEntities;
    }

    Turns blockEntityTurns() {
        return this.blockEntityTurns;
    }

    public void run(BooleanSupplier haveTime) {
        this.scheduler.setIsolation(Vanadium.config().isolation);
        List<ServerLevel> levels = Lists.newArrayList(this.server.getAllLevels());
        ServerTickRateManager rate = this.server.tickRateManager();
        this.begins = System.nanoTime();
        // Measured from when the tick should end, not from now: after a long tick the next ones are short.
        if (Vanadium.config().carryOver && rate.runsNormally() && !rate.isSprinting()) {
            this.ends = this.begins + this.server.getNextTickTime() - Util.getNanos()
                    - (long) (rate.nanosecondsPerTick() * AFTER_FRAME);
        }
        try {
            Attempt.inFrame(() -> this.runSteps(levels, haveTime));
        } finally {
            this.ends = Long.MAX_VALUE;
            for (ServerLevel level : levels) {
                ((PlayerPositionsAccess) level).vanadium$setPlayerPositions(null);
            }
        }
    }

    /** Vanadium is disabled: {@link #run} starts afresh when it is enabled again. */
    public void stop() {
        this.entities.tasks().stop();
    }

    /**
     * How long the stage about to begin may take: until its {@code part} of the frame is over, or, when it begins late,
     * at least that part's minimum.
     */
    long timeFor(Part part) {
        if (this.ends == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }

        long until = this.begins + (long) ((this.ends - this.begins) * part.end);
        return Math.max(until - System.nanoTime(), part.leastNanos);
    }

    private void runSteps(List<ServerLevel> levels, BooleanSupplier haveTime) {
        List<ServerLevel> inTurn = Lists.newArrayList(levels);
        Collections.rotate(inTurn, -this.turn);
        this.turn = (this.turn + 1) % levels.size();

        this.step("level starts", () -> forEach(levels, level -> {
            level.handlingTick = true;
            ServerTickEvents.START_LEVEL_TICK.invoker().onStartTick(level);
            this.start(level);
        }));
        if (this.server.tickRateManager().runsNormally()) {
            this.step("scheduled ticks", () -> {
                this.scheduledTicks.runBlocks(inTurn, this.timeFor(Part.BLOCK_TICKS));
                this.scheduledTicks.runFluids(inTurn, this.timeFor(Part.FLUID_TICKS));
            });
        }
        this.step("chunks", () -> {
            locatePlayers(levels);
            forEach(inTurn, level -> this.tickChunks(level, haveTime));
        });
        this.step("entities", () -> {
            locatePlayers(levels);
            this.entities.run(this.timeFor(Part.ENTITIES));
        });
        this.step("block entities", () -> this.tickBlockEntities(levels));
        this.step("level ends", () -> forEach(levels, level -> {
            this.finish(level);
            ServerTickEvents.END_LEVEL_TICK.invoker().onEndTick(level);
        }));
    }

    private void step(String name, Runnable action) {
        TickProfile profile = this.scheduler.profile();
        long began = System.nanoTime();
        action.run();
        if (profile != null) {
            profile.recordPhase(name, System.nanoTime() - began);
        }
    }

    private static void forEach(List<ServerLevel> levels, Consumer<ServerLevel> action) {
        for (ServerLevel level : levels) {
            try {
                action.accept(level);
            } catch (Throwable failure) {
                throw LevelCrash.of(level, failure);
            }
        }
    }

    /** For what the next steps ask about players. */
    private static void locatePlayers(List<ServerLevel> levels) {
        if (!Vanadium.config().fastPaths) {
            return;
        }

        for (ServerLevel level : levels) {
            ((PlayerPositionsAccess) level).vanadium$setPlayerPositions(new PlayerPositions(level.players()));
        }
    }

    /** World border, weather, sleep, sky brightness and time. */
    private void start(ServerLevel level) {
        boolean runs = level.tickRateManager().runsNormally();
        level.environmentAttributes().invalidateTickCache();
        if (runs) {
            level.getWorldBorder().tick();
            level.advanceWeatherCycle();
        }

        GameRules rules = level.getGameRules();
        int sleepPercentage = rules.get(GameRules.PLAYERS_SLEEPING_PERCENTAGE);
        SleepStatus sleep = level.sleepStatus;
        if (sleep.areEnoughSleeping(sleepPercentage)
                && sleep.areEnoughDeepSleeping(sleepPercentage, level.players())) {
            Optional<Holder<WorldClock>> clock = level.dimensionType().defaultClock();
            if (rules.get(GameRules.ADVANCE_TIME) && clock.isPresent()) {
                this.server.clockManager().moveToTimeMarker(clock.get(), ClockTimeMarkers.WAKE_UP_FROM_SLEEP);
            }
            level.wakeUpAllPlayers();
            if (rules.get(GameRules.ADVANCE_WEATHER) && level.isRaining()) {
                level.resetWeatherCycle();
            }
        }

        level.updateSkyBrightness();
        if (runs) {
            level.tickTime();
        }
    }

    /** Raids, the chunk system with spawning and chunk ticks ({@link ChunkStage}), block events, the dragon fight. */
    private void tickChunks(ServerLevel level, BooleanSupplier haveTime) {
        boolean runs = level.tickRateManager().runsNormally();
        if (runs) {
            level.getRaids().tick(level);
        }
        level.getChunkSource().tick(haveTime, true);
        if (runs) {
            level.runBlockEvents();
        }
        level.handlingTick = false;

        if (level.getChunkSource().hasActiveTickets()) {
            level.resetEmptyTime();
        }
        if (!runs) {
            return;
        }

        level.emptyTime++;
        EnderDragonFight fight = level.getDragonFight();
        if (fight != null && this.entities.ticksEntities(level)) {
            fight.tick();
        }
    }

    private void tickBlockEntities(List<ServerLevel> levels) {
        long began = System.nanoTime();
        this.blockEntityTurns.begin(this.timeFor(Part.BLOCK_ENTITIES));
        this.scheduler.begin(this.blockEntities);
        forEach(levels, level -> {
            if (this.entities.ticksEntities(level)) {
                this.blockEntities.selectWorld(level.dimension().identifier().toString());
                level.tickBlockEntities();
            }
        });
        this.scheduler.run(this.blockEntities);
        this.blockEntityTurns.end(System.nanoTime() - began);

        TickProfile profile = this.scheduler.profile();
        if (profile != null) {
            profile.recordCarriedOver(Stage.BLOCK_ENTITY, this.blockEntityTurns.waiting());
        }
    }

    /** Entities that came and went, and what debug clients subscribe to. */
    private void finish(ServerLevel level) {
        level.entityManager.tick();
        LevelDebugSynchronizers debug = level.debugSynchronizers();
        if (debug.hasAnySubscriberFor(DebugSubscriptions.NEIGHBOR_UPDATES)) {
            level.neighborUpdater.setDebugListener(
                    pos -> debug.broadcastEventToTracking(pos, DebugSubscriptions.NEIGHBOR_UPDATES, pos));
        } else {
            level.neighborUpdater.setDebugListener(null);
        }
        debug.tick(this.server.debugSubscribers());
        level.getChunkSource().randomState().garbageCollect();
    }
}
