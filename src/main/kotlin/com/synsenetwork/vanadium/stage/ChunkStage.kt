package com.synsenetwork.vanadium.stage

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.ParallelChunkCache
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap
import com.synsenetwork.vanadium.collections.ConcurrentLongSet
import com.synsenetwork.vanadium.mixin.server.level.DistanceManagerAccessor
import com.synsenetwork.vanadium.mixin.server.level.SimulationChunkTrackerAccessor
import com.synsenetwork.vanadium.spawning.SpawnCounts
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.Turns
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongConsumer
import java.util.function.Consumer
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.MobCategory
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.LocalMobCapCalculator
import net.minecraft.world.level.NaturalSpawner
import net.minecraft.world.level.chunk.ChunkAccess
import net.minecraft.world.level.chunk.ImposterProtoChunk
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.gamerules.GameRules

/**
 * One level's SPAWNING and CHUNK stages: what `ServerChunkCache.tickChunks` queues, created with its chunk cache.
 * A tick runs, in vanilla's order:
 * 1. [beginTick] (`tickChunks` HEAD) starts the spawning stage. The spawn count ([countMobs]) follows.
 * 2. For each spawning chunk in vanilla's shuffled order, `tickSpawningChunk`: [tickSpawningChunk] when the
 *    whole call is queued, [spawn] when only the attempt is.
 * 3. [tickChunks] (`forEachBlockTickingChunk`): the spawning wave, then the separate block-ticking pass as the CHUNK
 *    wave. Both waves end before vanilla's next step.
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
 * time, thunder, eligibility, attempt) is one task of that chunk, so the server thread does not run the
 * per-chunk prelude serially. Server-thread only, except the tasks.
 */
class ChunkStage(
    private val cache: ServerChunkCache,
    private val level: ServerLevel,
    private val frame: Frame,
    private val scheduler: TickScheduler,
) {
    /** The spawn count `tickChunks` makes before spawning, skipped while nothing can use it. */
    val spawnCounts = SpawnCounts(level, cache.chunkMap, scheduler)

    private val spawning = RegionGrid(Stage.SPAWNING)
    private val spawningTurns = Turns(200)
    private val chunkTicks = RegionGrid(Stage.CHUNK)
    private val chunkTurns = Turns(500)
    private val structures = cache as? ParallelChunkCache

    /** Chunks with structures that reach into a spawning chunk and could not be looked up; the wave fills it. */
    private val missingStarts = ConcurrentLongSet()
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

    /** Kept as an object: a reference made per chunk would allocate. */
    private val tickChunk = Consumer<LevelChunk> { level.tickChunk(it, tickSpeed) }
    private var byPosition = Long2ObjectOpenHashMap<ChunkTask>()
    private var spare = Long2ObjectOpenHashMap<ChunkTask>()

    init {
        val name = level.dimension().identifier().toString()
        spawning.selectWorld(name)
        chunkTicks.selectWorld(name)
    }

    /** `tickChunks` HEAD: starts the spawning stage. */
    fun beginTick() {
        scheduler.begin(spawning)
        clearSpawningTasks()
    }

    /** Replaces `NaturalSpawner.createState`. The spawning chunks share the time that is left after it. */
    fun countMobs(spawningChunks: Int, chunks: NaturalSpawner.ChunkGetter, caps: LocalMobCapCalculator): NaturalSpawner.SpawnState {
        val state = spawnCounts.prepare(spawningChunks, chunks, caps)
        spawningTurns.begin(frame.timeFor(Frame.Part.SPAWNING))
        return state
    }

    /**
     * Replaces `tickSpawningChunk` when both `parallelSpawning` and `parallelChunkTicks` are on: queues one task
     * per chunk that increments inhabited time, checks thunder eligibility, and runs spawning in vanilla's order.
     */
    fun tickSpawningChunk(chunk: LevelChunk, categories: List<MobCategory>, state: NaturalSpawner.SpawnState) {
        if (!spawningTurns.next()) {
            chunk.incrementInhabitedTime()
            return
        }
        spawnState = state
        spawnCategories = categories
        val pos = chunk.pos
        val task = borrowSpawnTask(chunk, withThunder = true)
        spawning.enqueue(pos.x(), pos.z(), task)
    }

    /** Replaces `tickSpawningChunk`'s `spawnForChunk` when `parallelSpawning` is on without `parallelChunkTicks`. */
    fun spawn(chunk: LevelChunk, state: NaturalSpawner.SpawnState, categories: List<MobCategory>) {
        val config = Vanadium.config()
        if (!config.enabled || !config.parallelSpawning) {
            NaturalSpawner.spawnForChunk(level, chunk, state, categories)
            return
        }
        spawnState = state
        spawnCategories = categories
        val pos = chunk.pos
        val task = borrowSpawnTask(chunk, withThunder = false)
        spawning.enqueue(pos.x(), pos.z(), task)
    }

    /**
     * Replaces `tickChunks`' `forEachBlockTickingChunk`: finishes spawning before vanilla's block-ticking pass, then
     * runs that pass. With parallel chunk ticks the cached chunk tasks replace vanilla's iteration; otherwise
     * [original] ticks the chunks inline, between the same stage barriers.
     */
    fun tickChunks(map: ChunkMap, consumer: Consumer<LevelChunk>, original: Operation<Void>) {
        val spawningBegan = System.nanoTime()
        try {
            structures?.beginStructureWave()
            try {
                scheduler.run(spawning)
            } finally {
                structures?.endStructureWave()
            }
        } finally {
            clearSpawningTasks()
        }
        spawningTurns.end(System.nanoTime() - spawningBegan)
        loadMissingStarts()
        scheduler.profile()?.recordCarriedOver(Stage.SPAWNING, spawningTurns.waiting().toLong())
        scheduler.begin(chunkTicks)
        val config = Vanadium.config()
        if (config.enabled && config.parallelChunkTicks) {
            tickSpeed = level.gameRules.get(GameRules.RANDOM_TICK_SPEED)
            val began = System.nanoTime()
            chunkTurns.begin(frame.timeFor(Frame.Part.CHUNK_TICKS))
            refresh()
            for (i in 0 until count) {
                if (!chunkTurns.next()) continue
                val pos = positions[i]
                chunkTicks.enqueue(ChunkPos.getX(pos), ChunkPos.getZ(pos), tasks[i]!!)
            }
            scheduler.run(chunkTicks)
            chunkTurns.end(System.nanoTime() - began)
            scheduler.profile()?.recordCarriedOver(Stage.CHUNK, chunkTurns.waiting().toLong())
        } else {
            original.call(map, consumer)
        }
    }

    /** Asks for them; the chunks that need them spawn nothing until they are there. */
    internal fun loadMissingStarts() {
        val structures = structures ?: return
        while (!missingStarts.isEmpty()) structures.loadForAWhile(missingStarts.removeFirstLong(), ChunkStatus.STRUCTURE_STARTS)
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
     * ([withThunder]), then the spawn attempt. That looks up the structures that reach into the chunk, whose starts can lie
     * in chunks that are not loaded: near players who have just arrived, or where only the terrain around the players is.
     * Vanilla waits for them. Here such a chunk's spawning is left out until they are there.
     */
    internal inner class SpawnTask(
        var chunk: ChunkAccess? = null,
        customSpawn: Runnable? = null,
    ) : Runnable {
        var withThunder: Boolean = false

        private val spawn: Runnable = customSpawn ?: Runnable {
            val target = chunk as? LevelChunk ?: return@Runnable
            NaturalSpawner.spawnForChunk(level, target, spawnState!!, spawnCategories!!)
        }

        override fun run() {
            Attempt.tick(PASS, this)
        }

        internal fun pass() {
            val target = chunk ?: return
            if (withThunder) {
                val levelChunk = target as LevelChunk
                val pos = levelChunk.pos
                levelChunk.incrementInhabitedTime()
                if (cache.chunkMap.distanceManager.inEntityTickingRange(pos.pack())) {
                    level.tickThunder(levelChunk)
                }
                val categories = spawnCategories
                if (categories == null || categories.isEmpty() || !level.canSpawnEntitiesInChunk(pos)) return
            }
            if (findStructureStarts(target)) spawn.run()
        }
    }

    /** Whether every structure start referenced by [chunk] is loaded; those that are not go to [missingStarts]. */
    private fun findStructureStarts(chunk: ChunkAccess): Boolean {
        val structures = structures ?: return true
        // Read the backing map directly: getAllReferences() allocates an unmodifiable wrapper on every spawn task.
        val references = if (chunk is ImposterProtoChunk) chunk.wrapped.structureReferences else chunk.structureReferences
        if (references.isEmpty()) return true
        var found = true
        for (starts in references.values) {
            val iterator = starts.iterator()
            while (iterator.hasNext()) {
                val start = iterator.nextLong()
                if (structures.isAvailable(start, ChunkStatus.STRUCTURE_STARTS)) continue
                missingStarts.add(start)
                found = false
            }
        }
        return found
    }

    /**
     * One entity-ticking chunk position's random and precipitation ticks, the positions vanilla's
     * `forEachBlockTickingChunk` visits. The positions come from the simulation levels and are cached until that
     * map's [ConcurrentLongByteMap.version] changes ([refresh]), so an unchanged level only re-enqueues its cached
     * tasks. Each task resolves the visible holder and its ticking chunk when it runs, as vanilla does while it
     * iterates, so holders that appear, finish loading or unload without a level change are seen the same tick.
     * The order is the level map's, as in vanilla, which shuffles only the separate spawning pass.
     */
    private inner class ChunkTask(private val pos: Long) : Runnable {
        override fun run() {
            val chunk = if (structures != null && structures.isTrackingTickingChunks()) {
                structures.getTickingChunkNow(pos)
            } else {
                cache.getVisibleChunkIfPresent(pos)?.tickingChunk
            } ?: return
            Attempt.tick(tickChunk, chunk)
        }
    }

    private fun refresh() {
        val distances = cache.chunkMap.distanceManager
        val levels = ((distances as DistanceManagerAccessor).`vanadium$simulationChunkTracker`() as SimulationChunkTrackerAccessor)
            .`vanadium$chunks`() as? ConcurrentLongByteMap
        if (levels != null && levels.isVersioned) {
            // Version first: a write during the scan leaves the cache stale, and the next tick rebuilds it.
            val current = levels.version()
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
        val PASS = Consumer<SpawnTask> { it.pass() }
    }
}
