package com.synsenetwork.vanadium.stage

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.ParallelChunkCache
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap
import com.synsenetwork.vanadium.mixin.server.level.DistanceManagerAccessor
import com.synsenetwork.vanadium.mixin.server.level.SimulationChunkTrackerAccessor
import com.synsenetwork.vanadium.spawning.SpawnCounts
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.WorkerPool
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongConsumer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.function.Consumer
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.MobCategory
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.NaturalSpawner
import net.minecraft.world.level.chunk.ChunkAccess
import net.minecraft.world.level.chunk.ImposterProtoChunk
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.gamerules.GameRules

/**
 * One level's SPAWNING and CHUNK stages: what `ServerChunkCache.tickChunks` queues, created with its chunk cache.
 * A tick runs, in vanilla's order:
 * 1. [beginTick] (`tickChunks` HEAD) starts the spawning stage. The spawn count ([spawnCounts]) follows.
 * 2. For each spawning chunk in vanilla's shuffled order, `tickSpawningChunk`: [tickSpawningChunk] when the
 *    whole call is queued, [spawn] when only the attempt is.
 * 3. [tickChunks] (`forEachBlockTickingChunk`): the spawning wave, then the chunks it deferred, on this thread,
 *    then the separate block-ticking pass as the CHUNK wave. Both waves end before vanilla's next step.
 *
 * What runs where, by option:
 *
 * | `enabled` | `parallelChunkTicks` | `parallelSpawning` | thunder        | spawn attempt | chunk ticks |
 * |-----------|----------------------|--------------------|----------------|---------------|-------------|
 * | false     | any                  | any                | inline         | inline        | vanilla     |
 * | true      | false                | false              | inline         | inline        | vanilla     |
 * | true      | false                | true               | inline         | wave          | vanilla     |
 * | true      | true                 | false              | inline         | inline        | wave        |
 * | true      | true                 | true               | wave           | wave          | wave        |
 *
 * Inline, a chunk's thunder runs at vanilla's call, before that chunk's eligibility checks and spawn attempt,
 * whether or not an attempt follows. With both options on, vanilla's whole `tickSpawningChunk` body (inhabited
 * time, thunder, eligibility, attempt) is one task of that chunk, so the server thread no longer runs the
 * per-chunk prelude serially. Server-thread only, except the tasks.
 */
class ChunkStage(private val cache: ServerChunkCache, private val level: ServerLevel) {
    /** The spawn count `tickChunks` makes before spawning, skipped while nothing can use it. */
    val spawnCounts = SpawnCounts(level, cache.chunkMap)

    private val structures = cache as? ParallelChunkCache
    private val deferred = ConcurrentLinkedQueue<SpawnTask>()
    private val spawnPool = ArrayList<SpawnTask>()
    private var spawnCount = 0
    private var spawnState: NaturalSpawner.SpawnState? = null
    private var spawnCategories: List<MobCategory>? = null

    /** Read by chunk tasks during the wave; written before it. All chunks of one pass share the speed vanilla reads once. */
    @Volatile
    private var tickSpeed = 0
    private var version = UNVERSIONED
    private var positions = LongArray(INITIAL_CAPACITY)
    private var tasks = arrayOfNulls<ChunkTask>(INITIAL_CAPACITY)
    private var count = 0
    private var byPosition = Long2ObjectOpenHashMap<ChunkTask>()
    private var spare = Long2ObjectOpenHashMap<ChunkTask>()

    /** `tickChunks` HEAD: starts the spawning stage and drops what a failed wave left deferred. */
    fun beginTick() {
        Vanadium.scheduler.begin(Stage.SPAWNING)
        clearSpawningTasks()
        deferred.clear()
    }

    /**
     * Replaces `tickSpawningChunk` when both `parallelSpawning` and `parallelChunkTicks` are on: queues one task
     * per chunk that increments inhabited time, checks thunder eligibility, and runs spawning in vanilla's order.
     */
    fun tickSpawningChunk(chunk: LevelChunk, categories: List<MobCategory>, state: NaturalSpawner.SpawnState) {
        spawnState = state
        spawnCategories = categories
        val pos = chunk.pos
        val task = borrowSpawnTask(chunk, withThunder = true)
        Vanadium.scheduler.enqueue(Stage.SPAWNING, pos.x(), pos.z(), task, null)
    }

    /** Replaces `tickSpawningChunk`'s `spawnForChunk` when `parallelSpawning` is on without `parallelChunkTicks`. */
    fun spawn(chunk: LevelChunk, state: NaturalSpawner.SpawnState, categories: List<MobCategory>) {
        val config = Vanadium.config
        if (!config.enabled || !config.parallelSpawning) {
            NaturalSpawner.spawnForChunk(level, chunk, state, categories)
            return
        }
        spawnState = state
        spawnCategories = categories
        val pos = chunk.pos
        val task = borrowSpawnTask(chunk, withThunder = false)
        Vanadium.scheduler.enqueue(Stage.SPAWNING, pos.x(), pos.z(), task, null)
    }

    /**
     * Replaces `tickChunks`' `forEachBlockTickingChunk`: finishes spawning before vanilla's block-ticking pass, then
     * runs that pass. With parallel chunk ticks the cached chunk tasks replace vanilla's iteration; otherwise
     * [original] ticks the chunks inline, between the same stage barriers.
     */
    fun tickChunks(map: ChunkMap, consumer: Consumer<LevelChunk>, original: Operation<Void>) {
        val scheduler = Vanadium.scheduler
        try {
            structures?.beginStructureWave()
            try {
                scheduler.run(Stage.SPAWNING)
            } finally {
                structures?.endStructureWave()
            }
            runDeferred()
        } finally {
            clearSpawningTasks()
        }
        scheduler.begin(Stage.CHUNK)
        val config = Vanadium.config
        if (config.enabled && config.parallelChunkTicks) {
            tickSpeed = level.gameRules.get(GameRules.RANDOM_TICK_SPEED)
            refresh()
            for (i in 0 until count) {
                val pos = positions[i]
                scheduler.enqueue(Stage.CHUNK, ChunkPos.getX(pos), ChunkPos.getZ(pos), tasks[i]!!, null)
            }
        } else {
            original.call(map, consumer)
        }
        scheduler.run(Stage.CHUNK)
    }

    /** After the spawning wave: reruns the deferred chunks on this thread in the order they were deferred; returns how many. */
    internal fun runDeferred(): Int {
        var count = 0
        while (true) {
            val task = deferred.poll() ?: break
            count++
            try {
                task.spawn.run()
            } finally {
                task.chunk = null
                task.withThunder = false
            }
        }
        return count
    }

    private fun borrowSpawnTask(chunk: LevelChunk, withThunder: Boolean): SpawnTask {
        val index = spawnCount++
        val task = if (index < spawnPool.size) {
            spawnPool[index]
        } else {
            SpawnTask().also { spawnPool.add(it) }
        }
        task.chunk = chunk
        task.withThunder = withThunder
        return task
    }

    private fun clearSpawningTasks() {
        for (i in 0 until spawnCount) {
            val task = spawnPool[i]
            task.chunk = null
            task.withThunder = false
        }
        spawnCount = 0
        spawnState = null
        spawnCategories = null
    }

    /** Current entity-ticking positions, in visit order. For checks; server thread. */
    fun cachedPositions(): LongArray = positions.copyOf(count)

    /**
     * One chunk's spawning-pass task: optionally runs inhabited-time/thunder and spawn-eligibility checks
     * ([withThunder]), then the spawn attempt. Spawn checks look up structure starts, which can be chunks that
     * only the server thread can still load or generate, and the server thread is busy in the same wave (and loading
     * there would run chunk-system work alongside the workers). Such a chunk's spawning is deferred instead, then
     * reruns on the server thread after the wave ([runDeferred]), where vanilla's blocking lookup is safe. Deferred
     * chunks keep their thunder-then-spawn order; deferral is rare outside joins and exploration, when nearby
     * structure chunks are still generating.
     */
    internal inner class SpawnTask(
        var chunk: ChunkAccess? = null,
        customSpawn: Runnable? = null,
    ) : Runnable {
        var withThunder: Boolean = false

        val spawn: Runnable = customSpawn ?: Runnable {
            val target = chunk as? LevelChunk ?: return@Runnable
            NaturalSpawner.spawnForChunk(level, target, spawnState!!, spawnCategories!!)
        }

        override fun run() {
            val target = chunk ?: return
            if (withThunder) {
                val levelChunk = target as LevelChunk
                val pos = levelChunk.pos
                levelChunk.incrementInhabitedTime()
                if (cache.chunkMap.distanceManager.inEntityTickingRange(pos.pack())) {
                    level.tickThunder(levelChunk)
                }
                val categories = spawnCategories
                if (categories == null || categories.isEmpty() || !level.canSpawnEntitiesInChunk(pos)) {
                    chunk = null
                    withThunder = false
                    return
                }
            }
            // Checking first keeps the common deferral free of partial spawns; the signal catches other lookups.
            if (!structureStartsAvailable(target) || !WorkerPool.runDeferrable(spawn)) {
                deferred.add(this)
            } else {
                chunk = null
                withThunder = false
            }
        }
    }

    /** Whether every structure start referenced by [chunk] can be read without the server thread. */
    private fun structureStartsAvailable(chunk: ChunkAccess): Boolean {
        val structures = structures ?: return true
        if (!WorkerPool.isWorkerThread() && !WorkerPool.isParallelWaveCaller()) return true
        // Read the backing map directly: getAllReferences() allocates an unmodifiable wrapper on every spawn task.
        val references = if (chunk is ImposterProtoChunk) chunk.wrapped.structureReferences else chunk.structureReferences
        if (references.isEmpty()) return true
        for (starts in references.values) {
            val iterator = starts.iterator()
            while (iterator.hasNext()) {
                if (!structures.isAvailable(iterator.nextLong(), ChunkStatus.STRUCTURE_STARTS)) return false
            }
        }
        return true
    }

    /**
     * One entity-ticking chunk position's random and precipitation ticks, the positions vanilla's
     * `forEachBlockTickingChunk` visits. The positions come from the simulation levels and are cached until that
     * map's [ConcurrentLongByteMap.version] changes ([refresh]), so an unchanged level only re-enqueues its cached
     * tasks. Each task resolves the visible holder and its ticking chunk when it runs, as vanilla does while it
     * iterates, so holders that appear, finish loading or unload without a level change are seen the same tick.
     * The order is the level map's, as before; vanilla shuffles only the separate spawning pass.
     */
    private inner class ChunkTask(private val pos: Long) : Runnable {
        override fun run() {
            val chunk = if (structures != null && structures.isTrackingTickingChunks()) {
                structures.getTickingChunkNow(pos)
            } else {
                cache.getVisibleChunkIfPresent(pos)?.tickingChunk
            } ?: return
            level.tickChunk(chunk, tickSpeed)
        }
    }

    private fun refresh() {
        val distances = cache.chunkMap.distanceManager
        val levels = ((distances as DistanceManagerAccessor).`vanadium$simulationChunkTracker`() as SimulationChunkTrackerAccessor)
            .`vanadium$chunks`() as? ConcurrentLongByteMap
        if (levels != null && levels.isVersioned) {
            // Version first: a write during the scan leaves the cache stale, and the next tick rebuilds it.
            val current = levels.version
            if (current == version) return
            version = current
            rebuild { visit -> levels.forEachEntry { key, level -> if (ChunkLevel.isEntityTicking(level.toInt())) visit.accept(key) } }
        } else {
            version = UNVERSIONED
            rebuild { visit -> distances.forEachEntityTickingChunk(visit) }
        }
    }

    private inline fun rebuild(scan: (LongConsumer) -> Unit) {
        val previous = byPosition
        val next = spare
        count = 0
        scan(LongConsumer { pos ->
            if (next.containsKey(pos)) return@LongConsumer
            val task = previous.remove(pos) ?: ChunkTask(pos)
            next.put(pos, task)
            if (count == positions.size) {
                positions = positions.copyOf(count * 2)
                tasks = tasks.copyOf(count * 2)
            }
            positions[count] = pos
            tasks[count++] = task
        })
        tasks.fill(null, count, tasks.size)
        previous.clear()
        byPosition = next
        spare = previous
    }

    private companion object {
        const val INITIAL_CAPACITY = 256
        const val UNVERSIONED = Long.MIN_VALUE
    }
}
