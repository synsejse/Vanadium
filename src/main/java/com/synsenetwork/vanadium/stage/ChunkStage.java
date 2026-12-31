package com.synsenetwork.vanadium.stage;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.Turns;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.SimulationChunkTracker;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * One level's SPAWNING and CHUNK stages: what {@code ServerChunkCache.tickChunks} queues, created with its chunk cache.
 * A tick runs, in vanilla's order:
 * <ol>
 * <li>{@link #beginTick} ({@code tickChunks} HEAD) starts the spawning stage. The spawn count ({@link #countMobs})
 * follows.
 * <li>For each spawning chunk in vanilla's shuffled order, {@code tickSpawningChunk}: {@link #tickSpawningChunk} when
 * the whole call is queued, {@link #spawn} when only the attempt is.
 * <li>{@link #tickChunks} ({@code forEachBlockTickingChunk}): the spawning wave, then the separate block-ticking pass
 * as the CHUNK wave. Both waves end before vanilla's next step.
 * </ol>
 *
 * <p>What runs where, by option:
 * <pre>
 * enabled   parallelChunkTicks   parallelSpawning   thunder   spawn attempt   chunk ticks
 * false     any                  any                inline    inline          vanilla
 * true      false                false              inline    inline          vanilla
 * true      false                true               inline    wave            vanilla
 * true      true                 false              inline    inline          wave
 * true      true                 true               wave      wave            wave
 * </pre>
 *
 * <p>Inline, a chunk's thunder runs at vanilla's call, before that chunk's eligibility checks and spawn attempt,
 * whether or not an attempt follows. With both options on, vanilla's whole {@code tickSpawningChunk} body (inhabited
 * time, thunder, eligibility, attempt) is one task of that chunk, so the server thread does not run the per-chunk
 * prelude serially. Server thread only, except the tasks.
 */
public final class ChunkStage {
    /** Chunks that spawn, and that tick, however little time there is. */
    private static final int LEAST_SPAWNING_CHUNKS = 200;
    private static final int LEAST_TICKING_CHUNKS = 500;

    /**
     * One chunk's spawning-pass task: optionally runs inhabited-time/thunder and spawn-eligibility checks
     * ({@link #withThunder}), then the spawn attempt. That looks up the structures that reach into the chunk, whose
     * starts can lie in chunks that are not loaded: near players who have just arrived, or where only the terrain
     * around the players is. Vanilla waits for them. Here such a chunk's spawning is left out until they are there.
     */
    public final class SpawnTask implements Runnable {
        /** Kept as an object: a reference made per chunk would allocate. */
        private static final Consumer<SpawnTask> PASS = SpawnTask::pass;

        private final Runnable spawn;

        /** Null while the task is not in use. */
        private @Nullable LevelChunk chunk;
        private boolean withThunder;

        private SpawnTask() {
            this.spawn = this::spawnMobs;
        }

        /** For the live checks: {@code spawn} takes the place of the attempt. */
        public SpawnTask(LevelChunk chunk, Runnable spawn) {
            this.chunk = chunk;
            this.spawn = spawn;
        }

        @Override
        public void run() {
            Attempt.tick(PASS, this);
        }

        private void pass() {
            LevelChunk chunk = Objects.requireNonNull(this.chunk);
            if (this.withThunder) {
                ServerLevel level = ChunkStage.this.level;
                ChunkPos pos = chunk.getPos();
                chunk.incrementInhabitedTime();
                if (ChunkStage.this.cache.chunkMap.getDistanceManager().inEntityTickingRange(pos.pack())) {
                    level.tickThunder(chunk);
                }
                if (ChunkStage.this.spawnCategories.isEmpty() || !level.canSpawnEntitiesInChunk(pos)) {
                    return;
                }
            }
            if (ChunkStage.this.findStructureStarts(chunk)) {
                this.spawn.run();
            }
        }

        private void spawnMobs() {
            NaturalSpawner.spawnForChunk(ChunkStage.this.level, Objects.requireNonNull(this.chunk),
                    Objects.requireNonNull(ChunkStage.this.spawnState), ChunkStage.this.spawnCategories);
        }
    }

    /**
     * One entity-ticking chunk position's random and precipitation ticks, the positions vanilla's
     * {@code forEachBlockTickingChunk} visits. The positions come from the simulation levels and are cached until that
     * map's {@link ConcurrentLongByteMap#version} changes ({@link #refresh}), so an unchanged level only re-enqueues
     * its cached tasks. Each task looks its ticking chunk up when it runs, as vanilla does while it iterates, so chunks
     * that finish loading or unload without a level change are seen the same tick. The order is the level map's, as in
     * vanilla, which shuffles only the separate spawning pass.
     */
    private final class ChunkTask implements Runnable {
        /** Packed. */
        private long pos;

        @Override
        public void run() {
            LevelChunk chunk = ChunkStage.this.cache.getTickingChunkNow(this.pos);
            if (chunk != null) {
                Attempt.tick(ChunkStage.this.tickChunk, chunk);
            }
        }
    }

    private final ParallelChunkCache cache;
    private final ServerLevel level;
    private final Frame frame;
    private final TickScheduler scheduler;

    /** The spawn count {@code tickChunks} makes before spawning, skipped while nothing can use it. */
    private final SpawnCounts spawnCounts;

    private final RegionGrid spawning = new RegionGrid(Stage.SPAWNING);
    private final Turns spawningTurns = new Turns(LEAST_SPAWNING_CHUNKS);

    /** Reused; the running tick has the first {@link #usedSpawnTasks}. */
    private final List<SpawnTask> spawnTasks = new ArrayList<>();
    private int usedSpawnTasks;

    /** What the running tick's {@code tickSpawningChunk}s were called with. Written before the wave, read in it. */
    private NaturalSpawner.@Nullable SpawnState spawnState;
    private List<MobCategory> spawnCategories = List.of();

    /** Chunks with structures that reach into a spawning chunk and could not be looked up; the wave fills it. */
    private final ConcurrentLongSet missingStarts = new ConcurrentLongSet();

    private final RegionGrid chunkTicks = new RegionGrid(Stage.CHUNK);
    private final Turns chunkTurns = new Turns(LEAST_TICKING_CHUNKS);

    /** Kept as an object: a reference made per chunk would allocate. */
    private final Consumer<LevelChunk> tickChunk;

    /** The random tick speed, which vanilla too reads once for all chunks. Written before the wave, read in it. */
    private int tickSpeed;

    /** Reused; the first {@link #usedChunkTasks} are those of the entity-ticking positions as of {@link #version}. */
    private final List<ChunkTask> chunkTasks = new ArrayList<>();
    private int usedChunkTasks;

    /** Of the simulation levels; at 0 there are none. */
    private long version;

    public ChunkStage(ParallelChunkCache cache, ServerLevel level, Frame frame, TickScheduler scheduler) {
        this.cache = cache;
        this.level = level;
        this.frame = frame;
        this.scheduler = scheduler;
        this.spawnCounts = new SpawnCounts(level, scheduler);
        this.tickChunk = chunk -> level.tickChunk(chunk, this.tickSpeed);

        String name = level.dimension().identifier().toString();
        this.spawning.selectWorld(name);
        this.chunkTicks.selectWorld(name);
    }

    public SpawnCounts spawnCounts() {
        return this.spawnCounts;
    }

    /** {@code tickChunks} HEAD: starts the spawning stage. */
    public void beginTick() {
        this.scheduler.begin(this.spawning);
        this.clearSpawning();
    }

    /** Replaces {@code NaturalSpawner.createState}. The spawning chunks share the time that is left after it. */
    public NaturalSpawner.SpawnState countMobs(int spawningChunks, NaturalSpawner.ChunkGetter chunks,
                                               LocalMobCapCalculator caps) {
        NaturalSpawner.SpawnState state = this.spawnCounts.prepare(spawningChunks, chunks, caps);
        this.spawningTurns.begin(this.frame.timeFor(Frame.Part.SPAWNING));
        return state;
    }

    /**
     * Replaces {@code tickSpawningChunk} when both {@code parallelSpawning} and {@code parallelChunkTicks} are on:
     * queues one task per chunk that increments inhabited time, checks thunder eligibility, and runs spawning in
     * vanilla's order.
     */
    public void tickSpawningChunk(LevelChunk chunk, List<MobCategory> categories, NaturalSpawner.SpawnState state) {
        if (!this.spawningTurns.next()) {
            chunk.incrementInhabitedTime();
            return;
        }

        SpawnTask task = this.enqueueSpawning(chunk, categories, state);
        task.withThunder = true;
    }

    /**
     * Replaces {@code tickSpawningChunk}'s {@code spawnForChunk} when {@code parallelSpawning} is on without
     * {@code parallelChunkTicks}.
     */
    public void spawn(LevelChunk chunk, List<MobCategory> categories, NaturalSpawner.SpawnState state) {
        VanadiumConfig config = Vanadium.config();
        if (!config.enabled || !config.parallelSpawning) {
            NaturalSpawner.spawnForChunk(this.level, chunk, state, categories);
            return;
        }

        this.enqueueSpawning(chunk, categories, state);
    }

    private SpawnTask enqueueSpawning(LevelChunk chunk, List<MobCategory> categories,
                                      NaturalSpawner.SpawnState state) {
        this.spawnCategories = categories;
        this.spawnState = state;
        if (this.usedSpawnTasks == this.spawnTasks.size()) {
            this.spawnTasks.add(new SpawnTask());
        }
        SpawnTask task = this.spawnTasks.get(this.usedSpawnTasks++);
        task.chunk = chunk;
        this.spawning.enqueue(chunk.getPos().x(), chunk.getPos().z(), task);
        return task;
    }

    private void clearSpawning() {
        for (int i = 0; i < this.usedSpawnTasks; i++) {
            SpawnTask task = this.spawnTasks.get(i);
            task.chunk = null;
            task.withThunder = false;
        }
        this.usedSpawnTasks = 0;
        this.spawnCategories = List.of();
        this.spawnState = null;
    }

    /**
     * Replaces {@code tickChunks}' {@code forEachBlockTickingChunk}: finishes spawning before vanilla's block-ticking
     * pass, then runs that pass. With parallel chunk ticks the cached chunk tasks replace vanilla's iteration;
     * otherwise {@code original} ticks the chunks inline, between the same stage barriers.
     */
    public void tickChunks(ChunkMap map, Consumer<LevelChunk> consumer, Operation<Void> original) {
        this.runSpawning();

        this.scheduler.begin(this.chunkTicks);
        VanadiumConfig config = Vanadium.config();
        if (!config.enabled || !config.parallelChunkTicks) {
            original.call(map, consumer);
            return;
        }

        this.tickSpeed = this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
        long began = System.nanoTime();
        this.chunkTurns.begin(this.frame.timeFor(Frame.Part.CHUNK_TICKS));
        this.refresh();
        for (int i = 0; i < this.usedChunkTasks; i++) {
            if (this.chunkTurns.next()) {
                ChunkTask task = this.chunkTasks.get(i);
                this.chunkTicks.enqueue(ChunkPos.getX(task.pos), ChunkPos.getZ(task.pos), task);
            }
        }
        this.scheduler.run(this.chunkTicks);
        this.chunkTurns.end(System.nanoTime() - began);
        this.recordCarriedOver(Stage.CHUNK, this.chunkTurns);
    }

    private void runSpawning() {
        long began = System.nanoTime();
        this.cache.beginStructureWave();
        try {
            this.scheduler.run(this.spawning);
        } finally {
            this.cache.endStructureWave();
            this.clearSpawning();
        }
        this.spawningTurns.end(System.nanoTime() - began);
        this.loadMissingStarts();
        this.recordCarriedOver(Stage.SPAWNING, this.spawningTurns);
    }

    private void recordCarriedOver(Stage stage, Turns turns) {
        TickProfile profile = this.scheduler.profile();
        if (profile != null) {
            profile.recordCarriedOver(stage, turns.waiting());
        }
    }

    /** Whether every structure start that {@code chunk} refers to is there; asks for those that are not, later. */
    private boolean findStructureStarts(LevelChunk chunk) {
        // The map itself: getAllReferences() allocates an unmodifiable wrapper on every spawn task.
        if (chunk.structureReferences.isEmpty()) {
            return true;
        }

        boolean found = true;
        for (LongSet starts : chunk.structureReferences.values()) {
            for (LongIterator iterator = starts.iterator(); iterator.hasNext(); ) {
                long start = iterator.nextLong();
                if (this.cache.getChunk(ChunkPos.getX(start), ChunkPos.getZ(start), ChunkStatus.STRUCTURE_STARTS,
                        false) == null) {
                    this.missingStarts.add(start);
                    found = false;
                }
            }
        }
        return found;
    }

    /**
     * Asks for the structure starts that were missing; the chunks that need them spawn nothing until they are there.
     * Public for the live checks.
     */
    public void loadMissingStarts() {
        while (!this.missingStarts.isEmpty()) {
            this.cache.loadForAWhile(this.missingStarts.removeFirstLong(), ChunkStatus.STRUCTURE_STARTS);
        }
    }

    /** Brings the chunk tasks up to date with the simulation levels. */
    private void refresh() {
        SimulationChunkTracker tracker = this.cache.chunkMap.getDistanceManager().simulationChunkTracker;
        ConcurrentLongByteMap levels = (ConcurrentLongByteMap) tracker.chunks;
        // Version first: a write during the scan leaves the cache stale, and the next tick scans again.
        long current = levels.version();
        if (current == this.version) {
            return;
        }

        this.version = current;
        this.usedChunkTasks = 0;
        levels.forEach((pos, level) -> {
            if (!ChunkLevel.isEntityTicking(level)) {
                return;
            }

            if (this.usedChunkTasks == this.chunkTasks.size()) {
                this.chunkTasks.add(new ChunkTask());
            }
            this.chunkTasks.get(this.usedChunkTasks++).pos = pos;
        });
    }

    /** Current entity-ticking positions, in visit order. For checks; server thread. */
    public long[] cachedPositions() {
        return this.chunkTasks.stream().limit(this.usedChunkTasks).mapToLong(task -> task.pos).toArray();
    }
}
