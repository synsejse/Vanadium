package com.synsenetwork.vanadium.spawning

import com.synsenetwork.vanadium.entity.ColumnScan
import com.synsenetwork.vanadium.tick.PreparationKind
import com.synsenetwork.vanadium.tick.TickScheduler
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import java.lang.reflect.Field
import java.util.function.Predicate
import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.LocalMobCapCalculator
import net.minecraft.world.level.NaturalSpawner

/** Count stable entity batches independently, then combine state before any spawn callback can run. */
object SpawnPreparation {
    private const val MIN_PARALLEL_ENTITIES = 1024
    private const val TARGET_ENTITIES_PER_JOB = 256

    /** What visiting one chunk column of the section index costs, in entities (a few cache misses either way). */
    private const val COLUMN_COST = 2
    private val C2ME_FILTER = FilteredSource.find("com.ishland.c2me.base.common.util.FilteringIterable")

    private class SourceCapture {
        var entities: Iterable<Entity>? = null
    }

    private val sourceCapture = ThreadLocal<SourceCapture?>()
    private val sharedPlayersNear = ThreadLocal<Long2ObjectMap<List<ServerPlayer>>?>()
    private val sharedPlayerSnapshot = ThreadLocal<SpawningPlayerSnapshot?>()

    /** Shared per-chunk player cache for parallel jobs constructed inside [count], or null outside. */
    @JvmStatic
    fun sharedPlayersNear(): Long2ObjectMap<List<ServerPlayer>>? = sharedPlayersNear.get()

    /** Shared player snapshot for parallel jobs constructed inside [count], or null outside. */
    @JvmStatic
    fun sharedPlayerSnapshot(): SpawningPlayerSnapshot? = sharedPlayerSnapshot.get()

    /**
     * Replaces `tickChunks`' `createState` with parallel spawning on: the world's entities, counted in slices.
     * The caller ([SpawnCounts.prepare]) decides that parallel spawning is on.
     */
    fun count(scheduler: TickScheduler, chunkCount: Int, level: ServerLevel, chunks: NaturalSpawner.ChunkGetter,
              localCaps: LocalMobCapCalculator, chunkMap: ChunkMap): NaturalSpawner.SpawnState {
        val shared = localCaps.playersNearChunk
        val snapshot = (localCaps as LocalMobCapAccess).`vanadium$playerSnapshot`()
        return count(scheduler, chunkCount, level, capture(chunkCount, level, chunks, localCaps), chunks, localCaps) {
            val previous = sharedPlayersNear.get()
            val previousSnapshot = sharedPlayerSnapshot.get()
            sharedPlayersNear.set(shared)
            sharedPlayerSnapshot.set(snapshot)
            try {
                LocalMobCapCalculator(chunkMap)
            } finally {
                if (previous == null) sharedPlayersNear.remove() else sharedPlayersNear.set(previous)
                if (previousSnapshot == null) sharedPlayerSnapshot.remove() else sharedPlayerSnapshot.set(previousSnapshot)
            }
        }
    }

    /**
     * The entity input `createState` would count, after other mods' wrappers (notably Lithium's section
     * iteration and C2ME's simulated-chunk filter). This empty pass creates only an empty state and reads no
     * entity: both wrappers are lazy, and per-entity work stays in the worker slices.
     */
    internal fun capture(chunkCount: Int, level: ServerLevel, chunks: NaturalSpawner.ChunkGetter,
                         localCaps: LocalMobCapCalculator): Iterable<Entity> {
        val capture = SourceCapture()
        sourceCapture.set(capture)
        try {
            NaturalSpawner.createState(chunkCount, level, chunks, localCaps)
        } finally {
            sourceCapture.remove()
        }
        return checkNotNull(capture.entities)
    }

    /**
     * Counts [entities], in parallel slices once there are enough. [jobCaps] makes each parallel job's empty local cap
     * calculator (vanilla's: a fresh one over the chunk map). Live checks and benchmarks count their own entity lists here.
     */
    internal fun count(
        scheduler: TickScheduler,
        chunkCount: Int,
        level: ServerLevel,
        entities: Iterable<Entity>,
        chunks: NaturalSpawner.ChunkGetter,
        localCaps: LocalMobCapCalculator,
        jobCaps: () -> LocalMobCapCalculator,
    ): NaturalSpawner.SpawnState {
        // C2ME restricts counting to simulated chunks through an unsized filtering wrapper; unwrap it so
        // the per-entity chunk lookup runs inside the parallel batches instead of a serial copy.
        var source = entities
        var filter: Predicate<Entity>? = null
        val wrapper = C2ME_FILTER
        if (wrapper != null && wrapper.matches(entities)) {
            val delegate = wrapper.delegate(entities)
            if (delegate is Collection<Entity> || delegate is ColumnScan<*>) {
                filter = wrapper.predicate(entities)
                source = delegate
            }
        }
        // Lithium's section iteration: split the index's column slots, weighted by what the previous count saw in
        // each, without reading any column here. The jobs walk their columns themselves.
        if (source is ColumnScan<*>) {
            @Suppress("UNCHECKED_CAST")
            val columns = source as ColumnScan<Entity>
            val cost = columns.weight() + columns.size().toLong() * COLUMN_COST
            if (cost < MIN_PARALLEL_ENTITIES) return createState(chunkCount, level, columns.range(0, columns.size(), filter), chunks, localCaps)
            val parts = minOf(scheduler.workerCount().toLong() + 1, (cost + TARGET_ENTITIES_PER_JOB - 1) / TARGET_ENTITIES_PER_JOB)
            val bounds = columns.split(parts.toInt(), COLUMN_COST)
            return countJobs(scheduler, chunkCount, level, bounds.size - 1, chunks, localCaps, jobCaps) { job ->
                columns.range(bounds[job], bounds[job + 1], filter)
            }
        }
        if (source is Collection<Entity> && source.size < MIN_PARALLEL_ENTITIES) {
            return createState(chunkCount, level, source.filteredBy(filter), chunks, localCaps)
        }
        // Unsized, possibly single-pass iterables from other mods are copied once.
        val snapshot = if (source is Collection<Entity>) ArrayList(source) else source.toCollection(ArrayList())
        return countSlices(scheduler, chunkCount, level, snapshot.size, chunks, localCaps, jobCaps) { from, to ->
            snapshot.subList(from, to).filteredBy(filter)
        }
    }

    /** Counts [size] entities, read through [slice] in contiguous ranges, in one preparation wave once there are enough. */
    private inline fun countSlices(
        scheduler: TickScheduler,
        chunkCount: Int,
        level: ServerLevel,
        size: Int,
        chunks: NaturalSpawner.ChunkGetter,
        localCaps: LocalMobCapCalculator,
        noinline jobCaps: () -> LocalMobCapCalculator,
        crossinline slice: (from: Int, to: Int) -> Iterable<Entity>,
    ): NaturalSpawner.SpawnState {
        if (size < MIN_PARALLEL_ENTITIES) return createState(chunkCount, level, slice(0, size), chunks, localCaps)
        val jobs = minOf(scheduler.workerCount() + 1, (size + TARGET_ENTITIES_PER_JOB - 1) / TARGET_ENTITIES_PER_JOB)
        val batchSize = (size + jobs - 1) / jobs
        return countJobs(scheduler, chunkCount, level, jobs, chunks, localCaps, jobCaps) { job ->
            slice(job * batchSize, minOf(size, (job + 1) * batchSize))
        }
    }

    /** Counts [jobs] consecutive batches, read through [batch], in one preparation wave, then merges them in order. */
    private inline fun countJobs(
        scheduler: TickScheduler,
        chunkCount: Int,
        level: ServerLevel,
        jobs: Int,
        chunks: NaturalSpawner.ChunkGetter,
        localCaps: LocalMobCapCalculator,
        noinline jobCaps: () -> LocalMobCapCalculator,
        crossinline batch: (job: Int) -> Iterable<Entity>,
    ): NaturalSpawner.SpawnState {
        if (jobs <= 1) return createState(chunkCount, level, batch(0), chunks, localCaps)
        val partial = arrayOfNulls<NaturalSpawner.SpawnState>(jobs)
        scheduler.prepare(PreparationKind.SPAWN_COUNTS, List(jobs) { job ->
            val entities = batch(job)
            Runnable {
                partial[job] = createState(chunkCount, level, entities, chunks, jobCaps())
            }
        })
        // Merge contiguous batches in source order, including charge order for floating-point sums.
        val result = partial[0]!!
        for (i in 1 until jobs) merge(result, partial[i]!!)
        return result
    }

    private val countingEntities = ThreadLocal<Iterable<Entity>?>()

    /** Use vanilla's level-aware 26.3 counting logic on one stable slice. */
    fun createState(chunkCount: Int, level: ServerLevel, entities: Iterable<Entity>,
                    chunks: NaturalSpawner.ChunkGetter, localCaps: LocalMobCapCalculator): NaturalSpawner.SpawnState {
        val previous = countingEntities.get()
        countingEntities.set(entities)
        try {
            return NaturalSpawner.createState(chunkCount, level, chunks, localCaps)
        } finally {
            if (previous == null) countingEntities.remove() else countingEntities.set(previous)
        }
    }

    @JvmStatic
    fun entitiesForCount(original: Iterable<Entity>): Iterable<Entity> {
        val capture = sourceCapture.get()
        if (capture != null) {
            capture.entities = original
            return emptyList()
        }
        return countingEntities.get() ?: original
    }

    internal fun merge(result: NaturalSpawner.SpawnState, state: NaturalSpawner.SpawnState) {
        for (entry in state.mobCategoryCounts.object2IntEntrySet()) {
            result.mobCategoryCounts.addTo(entry.key, entry.intValue)
        }
        (result as SpawnStateAccess).`vanadium$syncCategoryCounts`()
        result.spawnPotential.charges.addAll(state.spawnPotential.charges)
        val target = result.localMobCapCalculator
        val source = state.localMobCapCalculator
        if (target.playersNearChunk !== source.playersNearChunk) {
            target.playersNearChunk.putAll(source.playersNearChunk)
        }
        source.playerMobCounts.forEach { (player, counts) ->
            val existing = target.playerMobCounts[player]
            if (existing == null) {
                target.playerMobCounts[player] = counts
            } else {
                for (entry in counts.counts.object2IntEntrySet()) existing.counts.mergeInt(entry.key, entry.intValue, Int::plus)
            }
        }
        (target as LocalMobCapAccess).`vanadium$syncSnapshotCounts`()
    }

    /** A lazy filtered view; createState iterates it once. */
    private fun Iterable<Entity>.filteredBy(filter: Predicate<Entity>?): Iterable<Entity> =
        if (filter == null) this else Iterable { iterator().asSequence().filter(filter::test).iterator() }

    /** Reflective view of a mod's `(delegate, predicate)` filtering iterable. */
    private class FilteredSource(private val type: Class<*>, private val delegate: Field, private val predicate: Field) {
        fun matches(entities: Iterable<Entity>): Boolean = entities.javaClass == type

        @Suppress("UNCHECKED_CAST")
        fun delegate(entities: Iterable<Entity>): Iterable<Entity> = delegate.get(entities) as Iterable<Entity>

        @Suppress("UNCHECKED_CAST")
        fun predicate(entities: Iterable<Entity>): Predicate<Entity> = predicate.get(entities) as Predicate<Entity>

        companion object {
            /** Null when the mod is absent or its shape changed: callers keep the generic snapshot path. */
            fun find(className: String): FilteredSource? = try {
                val type = Class.forName(className, false, SpawnPreparation::class.java.classLoader)
                FilteredSource(type,
                    type.getDeclaredField("delegate").apply { isAccessible = true },
                    type.getDeclaredField("predicate").apply { isAccessible = true })
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: java.lang.reflect.InaccessibleObjectException) {
                null
            }
        }
    }
}
