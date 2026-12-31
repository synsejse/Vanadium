package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.stage.BlockEntityStage;
import com.synsenetwork.vanadium.stage.ChunkStage;
import com.synsenetwork.vanadium.stage.ChunkTickAccess;
import com.synsenetwork.vanadium.tick.RegionGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What the spawning and block-entity stages run inline and what they queue, for each option that switches them off,
 * called directly on a simulated chunk between ticks, on the server thread. Work is told apart by its profiler zones
 * ({@code tickThunder} pushes {@code thunder}, {@code spawnForChunk} pushes {@code spawner}, a block entity's ticker
 * its type). Only the server thread's zones are recorded: the fixture's wave has one region, which runs inline on its
 * caller, so zones recorded during the call are inline work and zones recorded by the stage's run are the wave.
 * <ul>
 * <li>Spawning ({@link #spawning}): thunder and the spawn attempt queue only with {@code enabled},
 * {@code parallelChunkTicks} and {@code parallelSpawning} all on; inline, each keeps vanilla's order (the thunder at
 * its own call, before the eligibility checks and the attempt). {@code parallelChunkTicks = false} keeps thunder inline
 * but still queues the attempt. The attempt uses the stored spawn state and no nearby player, so the local cap admits
 * no mob.
 * <li>Block entities ({@link #blockEntities}): a furnace's ticker queues only with {@code enabled} and
 * {@code parallelBlockEntities} on and no serial rule naming it.
 * </ul>
 */
final class StageDispatchChecks {
    private static final String THUNDER = "thunder";
    private static final String SPAWNER = "spawner";
    private static final String FURNACE = "minecraft:furnace";

    private static final Method TICK_SPAWNING_CHUNK = Reflection.method(ServerChunkCache.class, "tickSpawningChunk",
            LevelChunk.class, List.class, NaturalSpawner.SpawnState.class);

    private static final Field SPAWNING = Reflection.field(ChunkStage.class, "spawning");
    private static final Field TICKERS_IN_LEVEL = Reflection.field(LevelChunk.class, "tickersInLevel");

    /** The zones of what a call ran at once, and of what it left to the wave. */
    private record Dispatch(List<String> inline, List<String> wave) {
    }

    /** Options of the spawning stage, and what becomes of a chunk's tick with them. */
    private record SpawningCase(boolean enabled, boolean parallelSpawning, boolean parallelChunkTicks,
                                Dispatch expected) {
    }

    /** Options of the block-entity stage, and what becomes of a furnace's tick with them. */
    private record BlockEntityCase(boolean enabled, boolean parallelBlockEntities, List<String> serial,
                                   Dispatch expected) {
    }

    /** Records {@code thunder}, {@code spawner} and furnace zones in order. */
    private static final class ZoneRecorder implements ProfilerFiller {
        private final List<String> zones = new ArrayList<>();

        /** The zones since the last call. */
        List<String> take() {
            List<String> taken = List.copyOf(this.zones);
            this.zones.clear();
            return taken;
        }

        private void add(String zone) {
            if (zone.equals(THUNDER) || zone.equals(SPAWNER) || zone.equals(FURNACE)) {
                this.zones.add(zone);
            }
        }

        @Override
        public void startTick() {
        }

        @Override
        public void endTick() {
        }

        @Override
        public void push(String name) {
            this.add(name);
        }

        @Override
        public void push(Supplier<String> name) {
            this.add(name.get());
        }

        @Override
        public void pop() {
        }

        @Override
        public void popPush(String name) {
            this.add(name);
        }

        @Override
        public void popPush(Supplier<String> name) {
            this.add(name.get());
        }

        @Override
        public void markForCharting(MetricCategory category) {
        }

        @Override
        public void incrementCounter(String name, int amount) {
        }

        @Override
        public void incrementCounter(Supplier<String> name, int amount) {
        }
    }

    private final ServerLevel level;
    private final ServerChunkCache source;
    private final VanadiumServer vanadium = LiveServer.vanadium();
    private final ChunkPos pos;

    /** @param pos a chunk whose neighbours are all FULL, so that its block entities may tick in the wave */
    StageDispatchChecks(ServerLevel level, ChunkPos pos) {
        this.level = level;
        this.source = level.getChunkSource();
        this.pos = pos;
    }

    /**
     * Whether the chunk runs both halves of {@code tickSpawningChunk}: thunder needs entity ticking, the attempt
     * spawnability.
     */
    boolean ready() {
        return this.source.chunkMap.getDistanceManager().inEntityTickingRange(this.pos.pack())
                && this.level.canSpawnEntitiesInChunk(this.pos)
                && this.source.getChunkNow(this.pos.x(), this.pos.z()) != null;
    }

    void spawning() {
        check(this.ready(), "dispatch chunk " + this.pos + " is not entity ticking and spawnable");
        LevelChunk chunk = this.source.getChunkNow(this.pos.x(), this.pos.z());
        check(chunk != null, "dispatch chunk " + this.pos + " not loaded");
        NaturalSpawner.SpawnState state = this.source.getLastSpawnState();
        check(state != null, "no spawn state");

        VanadiumConfig config = Vanadium.config();
        check(config.enabled, "Vanadium disabled");
        boolean previousChunkTicks = config.parallelChunkTicks;
        boolean previousSpawning = config.parallelSpawning;
        List<SpawningCase> cases = List.of(
                new SpawningCase(true, false, true, new Dispatch(List.of(THUNDER, SPAWNER), List.of())),
                new SpawningCase(true, true, false, new Dispatch(List.of(THUNDER), List.of(SPAWNER))),
                new SpawningCase(false, true, true, new Dispatch(List.of(THUNDER, SPAWNER), List.of())),
                new SpawningCase(true, true, true, new Dispatch(List.of(), List.of(THUNDER, SPAWNER))));

        try {
            for (SpawningCase tested : cases) {
                config.enabled = tested.enabled;
                config.parallelSpawning = tested.parallelSpawning;
                config.parallelChunkTicks = tested.parallelChunkTicks;
                this.checkSpawning(tested, chunk, state);
            }
        } finally {
            config.enabled = true;
            config.parallelChunkTicks = previousChunkTicks;
            config.parallelSpawning = previousSpawning;
        }

        System.out.println("SPAWN_DISPATCH_CHECKS_PASSED chunk=" + this.pos);
    }

    private void checkSpawning(SpawningCase tested, LevelChunk chunk, NaturalSpawner.SpawnState state) {
        RegionGrid grid = Reflection.get(SPAWNING, ((ChunkTickAccess) this.source).vanadium$chunkStage());
        Dispatch ran = this.dispatch(grid, () ->
                Reflection.call(TICK_SPAWNING_CHUNK, this.source, chunk, List.of(MobCategory.MONSTER), state));
        check(ran.equals(tested.expected), "enabled=" + tested.enabled + " parallelSpawning=" + tested.parallelSpawning
                + " parallelChunkTicks=" + tested.parallelChunkTicks + difference(ran, tested.expected));
    }

    /** Begins the grid, runs the action and then the grid's wave, and tells the zones of each. */
    private Dispatch dispatch(RegionGrid grid, Runnable action) {
        this.vanadium.scheduler().begin(grid);
        ZoneRecorder zones = new ZoneRecorder();
        // Throws if another profiler is active on the server thread (metrics recording, tick profiling).
        try (Profiler.Scope _ = Profiler.use(zones)) {
            action.run();
            List<String> inline = zones.take();
            this.vanadium.scheduler().run(grid);
            return new Dispatch(inline, zones.take());
        }
    }

    private static String difference(Dispatch ran, Dispatch expected) {
        return " ran " + ran.inline + " inline and " + ran.wave + " in the wave, not " + expected.inline + " and "
                + expected.wave;
    }

    void blockEntities() {
        VanadiumConfig config = Vanadium.config();
        check(config.enabled, "Vanadium disabled");
        BlockPos block = this.pos.getBlockAt(8, 200, 8);
        boolean previousParallel = config.parallelBlockEntities;
        List<String> previousRules = config.serialBlockEntityTypes;

        Dispatch inline = new Dispatch(List.of(FURNACE), List.of());
        List<BlockEntityCase> cases = List.of(
                new BlockEntityCase(true, false, List.of(), inline),
                new BlockEntityCase(false, true, List.of(), inline),
                new BlockEntityCase(true, true, List.of(FURNACE), inline),
                new BlockEntityCase(true, true, List.of(), new Dispatch(List.of(), List.of(FURNACE))));

        try {
            // A stage of its own: the level's keeps its pending tickers and cached neighbourhood answer.
            BlockEntityStage stage = new BlockEntityStage(this.level, new ArrayList<>(), this.vanadium.frame(),
                    this.vanadium.scheduler());
            check(stage.ready(this.pos.pack()), "block-entity fixture chunk " + this.pos + " is not ready");

            for (BlockEntityCase tested : cases) {
                TickingBlockEntity ticker = this.placeFurnace(block);
                config.enabled = tested.enabled;
                config.parallelBlockEntities = tested.parallelBlockEntities;
                config.serialBlockEntityTypes = tested.serial;
                config.refreshSerialRules();
                stage.begin();
                Dispatch ran = this.dispatch(this.vanadium.frame().blockEntities(), () -> stage.tick(ticker));
                check(ran.equals(tested.expected), "enabled=" + tested.enabled + " parallelBlockEntities="
                        + tested.parallelBlockEntities + " serial=" + tested.serial
                        + difference(ran, tested.expected));
            }
        } finally {
            config.enabled = true;
            config.parallelBlockEntities = previousParallel;
            config.serialBlockEntityTypes = previousRules;
            config.refreshSerialRules();
            this.level.setBlock(block, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }

        System.out.println("BLOCK_ENTITY_DISPATCH_CHECKS_PASSED chunk=" + this.pos);
    }

    /** A fresh furnace each time: Lithium puts an idle one to sleep after its first tick. */
    private TickingBlockEntity placeFurnace(BlockPos block) {
        this.level.setBlock(block, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        check(this.level.setBlock(block, Blocks.FURNACE.defaultBlockState(), Block.UPDATE_ALL),
                "furnace fixture not placed at " + block);
        Map<BlockPos, TickingBlockEntity> tickers = Reflection.get(TICKERS_IN_LEVEL, this.level.getChunkAt(block));
        TickingBlockEntity ticker = tickers.get(block);
        check(ticker != null, "the furnace at " + block + " registered no ticker");
        return ticker;
    }
}
