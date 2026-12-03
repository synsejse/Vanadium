package com.synsenetwork.vanadium.chunk

import com.mojang.datafixers.DataFixer
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.tick.WorkerPool
import org.jctools.maps.NonBlockingHashMapLong
import net.minecraft.server.level.ChunkHolder
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.GenerationChunkHolder
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.Ticket
import net.minecraft.server.level.TicketType
import net.minecraft.util.Util
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.ChunkAccess
import net.minecraft.world.level.chunk.ChunkGenerator
import net.minecraft.world.level.chunk.ImposterProtoChunk
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.entity.ChunkStatusUpdateListener
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager
import net.minecraft.world.level.storage.LevelStorageSource
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ForkJoinWorkerThread
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Unconditional loaded-FULL lookups; vanilla/C2ME synchronous misses run on the server thread under load locks
 * ([ChunkLoadLocks]).
 */
class ParallelChunkCache(
    level: ServerLevel,
    storage: LevelStorageSource.LevelStorageAccess,
    dataFixer: DataFixer,
    structureManager: StructureTemplateManager,
    workerExecutor: Executor,
    generator: ChunkGenerator,
    viewDistance: Int,
    simulationDistance: Int,
    syncWrites: Boolean,
    statusListener: ChunkStatusUpdateListener,
) : ServerChunkCache(level, storage, dataFixer, structureManager, workerExecutor, generator, viewDistance,
    simulationDistance, syncWrites, statusListener) {

    /** Taken only on the server thread, which is the only thread that can finish a miss. */
    private val loadLocks = ChunkLoadLocks { mainThreadProcessor.isSameThread }

    /** Full chunks published by `LevelChunk.setLoaded`; removal matches the published instance. */
    private val loadedChunks = NonBlockingHashMapLong<LevelChunk>()

    /**
     * Loaded chunks that C2ME has promoted to `BLOCK_TICKING` (`c2me$setBlockTicking(true)`). Served lock-free
     * to avoid C2ME's `NewChunkHolderVanillaInterface.getTickingChunk()` synchronizing on `ItemHolder` and
     * allocating a `ChunkResult` + `CompletableFuture` on every call.
     */
    private val tickingChunks = NonBlockingHashMapLong<LevelChunk>()

    @Volatile
    private var trackingTickingChunks = false

    /**
     * Border proto-chunks (at `STRUCTURE_STARTS`/`STRUCTURE_REFERENCES`, outside [loadedChunks]) resolved during the
     * active spawning wave. Cleared immediately after the wave ([endStructureWave]) so chunks are never retained
     * across unloads and 36 spawning workers do not contend on the same structure-origin C2ME `ItemHolder`.
     */
    private val waveStructureChunks = NonBlockingHashMapLong<ChunkAccess>()

    @Volatile
    private var structureWaveActive = false

    private val loadLockMaintenance = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Vanadium-ChunkMaintenance-${level.dimension().identifier().path}").apply { isDaemon = true }
    }.apply {
        scheduleWithFixedDelay(loadLocks::evictIdle, LOCK_EVICT_SECONDS, LOCK_EVICT_SECONDS, TimeUnit.SECONDS)
    }

    override fun getChunk(chunkX: Int, chunkZ: Int, requiredStatus: ChunkStatus, load: Boolean): ChunkAccess? {
        // A server "Main" worker thread must not load chunks off the main thread; bounce it back.
        if (isMinecraftMainWorker(Thread.currentThread())) {
            return CompletableFuture.supplyAsync({ getChunk(chunkX, chunkZ, requiredStatus, load) }, mainThreadProcessor).join()
        }
        val pos = ChunkPos.pack(chunkX, chunkZ)
        val full = loadedChunks[pos]
        if (full != null) return full
        if (AsyncTasks.isAsyncTaskThread()) {
            return getChunkAsync(chunkX, chunkZ, pos, requiredStatus, load)
        }
        val worker = WorkerPool.isWorkerThread()
        var stalled: Runnable? = null
        if (worker || WorkerPool.isParallelWaveCaller()) {
            val cacheStructure = structureWaveActive && isStructureStatus(requiredStatus)
            if (cacheStructure) {
                val cached = waveStructureChunks[pos]
                if (cached != null && cached.persistedStatus.isOrAfter(requiredStatus)) return cached
            }
            // A wave participant: only a chunk the chunk system has already completed is used where it stands.
            // Anything else needs the server thread, mid-wave: chunk-system work would overlap the other
            // participants, so a deferrable task reruns after the wave instead.
            val holder = getVisibleChunkIfPresent(pos)
            if (holder != null) {
                val chunk = completed(holder, requiredStatus)
                if (chunk != null) {
                    if (cacheStructure) waveStructureChunks.putIfAbsent(pos, chunk)
                    return chunk
                }
            } else if (!load) {
                return null
            }
            val deferral = WorkerPool.deferToServerThread("chunk ($chunkX, $chunkZ) at $requiredStatus")
            if (deferral != null) throw deferral
            if (worker) {
                warnWorkerWait(chunkX, chunkZ, requiredStatus)
                stalled = Runnable { warnStalledWait(chunkX, chunkZ, requiredStatus) }
            }
        }
        // A worker's lookup runs on the wave's caller, the server thread, which serves it between its tasks.
        return loadLocks.load(pos, { getChunkUnderLoadLock(chunkX, chunkZ, pos, requiredStatus, load) }, stalled)
    }

    /** Under the load lock: the previous holder's full chunk was published by setLoaded before its load completed. */
    private fun getChunkUnderLoadLock(chunkX: Int, chunkZ: Int, pos: Long, status: ChunkStatus, load: Boolean): ChunkAccess? =
        loadedChunks[pos] ?: super.getChunk(chunkX, chunkZ, status, load)

    /**
     * Non-blocking region preload for [AsyncPortal]: adds a `TicketType.PORTAL` ticket (300-tick lifetime,
     * avoiding `TicketType.UNKNOWN`'s 1-tick expiry on ungenerated `FULL` chunks) and schedules all chunks in
     * the `(2*radius+1)^2` square concurrently on the server thread, waiting interruptibly off-thread.
     */
    fun preloadPortalChunks(center: ChunkPos, radius: Int, isCancelled: () -> Boolean) {
        if (AsyncTasks.isShuttingDown() || isCancelled()) return
        val futures = CompletableFuture.supplyAsync(
            {
                if (AsyncTasks.isShuttingDown() || isCancelled()) {
                    emptyList()
                } else {
                    addTicketWithRadius(TicketType.PORTAL, center, radius)
                    val list = ArrayList<CompletableFuture<*>>((radius * 2 + 1) * (radius * 2 + 1))
                    for (dx in -radius..radius) {
                        for (dz in -radius..radius) {
                            list.add(getChunkFutureMainThread(center.x() + dx, center.z() + dz, ChunkStatus.FULL, true))
                        }
                    }
                    list
                }
            },
            mainThreadProcessor,
        )
        try {
            val scheduled = futures.get()
            for (future in scheduled) {
                if (AsyncTasks.isShuttingDown() || isCancelled()) return
                future.get()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Async portal chunk preload interrupted").apply { initCause(e) }
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is CancellationException) throw cause
            throw RuntimeException("Async portal chunk preload failed around $center", cause ?: e)
        }
    }

    /**
     * Non-blocking chunk-status lookup for [AsyncTasks.AsyncTaskThread]: hits already-completed holders directly and
     * otherwise schedules [getChunkFutureMainThread] on the server thread without calling `managedBlock` there.
     * The server thread only creates the ticket/future and returns immediately; this thread waits interruptibly.
     *
     * For `load = true` at [ChunkStatus.FULL] (or if a 1-tick `TicketType.UNKNOWN` expires across a tick boundary),
     * a `TicketType.PORTAL` ticket is added so C2ME does not cancel the chunk load mid-flight.
     */
    private fun getChunkAsync(chunkX: Int, chunkZ: Int, pos: Long, requiredStatus: ChunkStatus, load: Boolean): ChunkAccess? {
        if (AsyncTasks.isShuttingDown()) throw CancellationException("Async task cancelled during server shutdown")
        val holder = getVisibleChunkIfPresent(pos)
        if (holder != null) {
            val chunk = completed(holder, requiredStatus)
            if (chunk != null) return chunk
        } else if (!load) {
            return null
        }
        var usePortalTicket = load && requiredStatus === ChunkStatus.FULL
        for (attempt in 0 until ASYNC_CHUNK_RETRIES) {
            val keepAliveTicket = usePortalTicket
            val future = CompletableFuture.supplyAsync(
                {
                    if (AsyncTasks.isShuttingDown()) {
                        CompletableFuture.failedFuture(CancellationException("Async task cancelled during server shutdown"))
                    } else {
                        if (keepAliveTicket) {
                            addTicket(Ticket(TicketType.PORTAL, ChunkLevel.byStatus(requiredStatus)), ChunkPos(chunkX, chunkZ))
                        }
                        getChunkFutureMainThread(chunkX, chunkZ, requiredStatus, load)
                    }
                },
                mainThreadProcessor,
            ).thenCompose { it }
            val chunk = try {
                val resolved = future.get().orElse(null)
                if (resolved is ImposterProtoChunk) resolved.wrapped else resolved
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Async task interrupted").apply { initCause(e) }
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is CancellationException) throw cause
                throw RuntimeException("Async chunk load failed for ($chunkX, $chunkZ) at $requiredStatus", cause ?: e)
            }
            if (chunk != null || !load || AsyncTasks.isShuttingDown()) return chunk
            // A 1-tick UNKNOWN ticket expired before generation completed; retry with a longer-lived PORTAL ticket.
            usePortalTicket = true
        }
        return null
    }

    /** Enables the short-lived spawning-wave proto-chunk structure cache; server thread, before `Stage.SPAWNING`. */
    fun beginStructureWave() {
        structureWaveActive = true
    }

    /** Clears the spawning-wave proto-chunk structure cache; server thread, right after `Stage.SPAWNING`. */
    fun endStructureWave() {
        structureWaveActive = false
        if (!waveStructureChunks.isEmpty()) waveStructureChunks.clear()
    }

    /**
     * Whether a worker can get [status] at packed [pos] without the server thread: a published full chunk, or a
     * holder that has already reached [status]. Never blocks. Without a holder it returns false at once; with one,
     * [completed] may start work toward [status] on that holder as a side effect (no holder is ever created).
     */
    fun isAvailable(pos: Long, status: ChunkStatus): Boolean {
        if (loadedChunks.containsKey(pos)) return true
        val cacheStructure = structureWaveActive && isStructureStatus(status)
        if (cacheStructure) {
            val cached = waveStructureChunks[pos]
            if (cached != null && cached.persistedStatus.isOrAfter(status)) return true
        }
        val holder = getVisibleChunkIfPresent(pos) ?: return false
        val chunk = completed(holder, status) ?: return false
        if (cacheStructure) waveStructureChunks.putIfAbsent(pos, chunk)
        return true
    }

    /**
     * C2ME's off-thread lookup: the chunk only if [holder] has already reached [status], else null. Never waits, but
     * `scheduleChunkGenerationTask` can start work on [holder] for an incomplete status: vanilla schedules [status]
     * when the holder's ticket level allows it, and C2ME's holder triggers its deferred load.
     */
    private fun completed(holder: ChunkHolder, status: ChunkStatus): ChunkAccess? {
        val chunk = holder.scheduleChunkGenerationTask(status, chunkMap).getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null)
        return if (chunk is ImposterProtoChunk) chunk.wrapped else chunk
    }

    /**
     * A worker task that cannot be deferred hands its lookup to the server thread and waits: that task stalls until
     * the server thread finishes its current task, and the chunk-system work runs beside the other workers.
     */
    private fun warnWorkerWait(chunkX: Int, chunkZ: Int, status: ChunkStatus) {
        val now = System.nanoTime()
        val last = lastWorkerWaitWarning.get()
        if (last != 0L && now - last < WORKER_WAIT_WARNING_NANOS || !lastWorkerWaitWarning.compareAndSet(last, now)) return
        Vanadium.LOGGER.warn("{} needs chunk ({}, {}) at {}, which only the server thread can load; the task waits while " +
            "the server thread loads it mid-wave. If this repeats, make this caller deferrable or serial",
            Thread.currentThread().name, chunkX, chunkZ, status, Throwable("waiting caller"))
    }

    /** The server thread has not served a worker's lookup for a long time: its own task is blocked or very slow. */
    private fun warnStalledWait(chunkX: Int, chunkZ: Int, status: ChunkStatus) {
        Vanadium.LOGGER.warn("{} is still waiting for the server thread to load chunk ({}, {}) at {}; the server " +
            "thread's current task has not finished. If it is blocked on a lock this task holds, the wave cannot end",
            Thread.currentThread().name, chunkX, chunkZ, status, Throwable("waiting caller"))
    }

    /** Packed positions of the published full chunks, for diagnostics and live checks. */
    fun loadedChunkPositions(): LongArray = loadedChunks.keySetLong()

    /** A full chunk without the shared four-entry vanilla cache, which is unsafe across threads. */
    override fun getChunkNow(chunkX: Int, chunkZ: Int): LevelChunk? =
        loadedChunks[ChunkPos.pack(chunkX, chunkZ)]

    /** Preserve ticket-level presence for chunks still loading, beyond the published FULL index. */
    override fun hasChunk(chunkX: Int, chunkZ: Int): Boolean =
        loadedChunks[ChunkPos.pack(chunkX, chunkZ)] != null || super.hasChunk(chunkX, chunkZ)

    /** Whether C2ME's `c2me$setBlockTicking` hook is feeding [tickingChunks]. */
    fun isTrackingTickingChunks(): Boolean = trackingTickingChunks

    /** Lock-free `ChunkHolder.getTickingChunk()` when [isTrackingTickingChunks] is active. */
    fun getTickingChunkNow(pos: Long): LevelChunk? = tickingChunks[pos]

    override fun isPositionTicking(chunkKey: Long): Boolean {
        if (trackingTickingChunks) {
            return level.shouldTickBlocksAt(chunkKey) && tickingChunks[chunkKey] != null
        }
        return super.isPositionTicking(chunkKey)
    }

    /** Called from `LevelChunk.setLoaded` on whichever thread (server or C2ME) changes the state. */
    fun onChunkLoaded(chunk: LevelChunk, loaded: Boolean) {
        val pos = chunk.pos.pack()
        synchronized(loadedChunks) {
            if (loaded) {
                loadedChunks.put(pos, chunk)
            } else {
                if (loadedChunks.get(pos) === chunk) loadedChunks.remove(pos)
                if (tickingChunks.get(pos) === chunk) tickingChunks.remove(pos)
            }
        }
    }

    /** Called from C2ME's `c2me$setBlockTicking` when a chunk enters or leaves `BLOCK_TICKING`. */
    fun onChunkBlockTicking(chunk: LevelChunk, ticking: Boolean) {
        val pos = chunk.pos.pack()
        if (!trackingTickingChunks) trackingTickingChunks = true
        synchronized(loadedChunks) {
            if (ticking) {
                if (loadedChunks.get(pos) === chunk) tickingChunks.put(pos, chunk)
            } else if (tickingChunks.get(pos) === chunk) {
                tickingChunks.remove(pos)
            }
        }
    }

    override fun close() {
        try {
            super.close()
        } finally {
            loadLockMaintenance.close()
            endStructureWave()
            synchronized(loadedChunks) {
                loadedChunks.clear()
                tickingChunks.clear()
            }
            loadLocks.evictIdle()
        }
    }

    private companion object {
        const val LOCK_EVICT_SECONDS = 30L
        const val WORKER_WAIT_WARNING_NANOS = 60_000_000_000L
        const val ASYNC_CHUNK_RETRIES = 3

        /** Shared by all worlds: one warning a minute is enough to name the caller. */
        val lastWorkerWaitWarning = AtomicLong()

        fun isStructureStatus(status: ChunkStatus): Boolean =
            status === ChunkStatus.STRUCTURE_STARTS || status === ChunkStatus.STRUCTURE_REFERENCES

        /** Minecraft owns this shared executor; only its identity is compared. */
        fun isMinecraftMainWorker(thread: Thread): Boolean =
            thread is ForkJoinWorkerThread && thread.pool === Util.backgroundExecutor().service()
    }
}
