package com.synsenetwork.vanadium.chunk

import com.mojang.datafixers.DataFixer
import com.synsenetwork.vanadium.diagnostics.ChunkMissEvent
import com.synsenetwork.vanadium.diagnostics.ChunkWaitEvent
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.NotThere
import com.synsenetwork.vanadium.tick.CurrentWave
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinWorkerThread
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ChunkHolder
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.GenerationChunkHolder
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.Ticket
import net.minecraft.server.level.TicketType
import net.minecraft.util.Mth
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
import net.minecraft.world.phys.AABB
import org.jctools.maps.NonBlockingHashMapLong

/**
 * Finds loaded full chunks without a lock, on any thread. One that is missing ends the [Attempt] that needs it; for anything
 * else the server thread waits as in vanilla.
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
        val inWave = CurrentWave.isInWave()
        val cacheStructure = inWave && structureWaveActive && isStructureStatus(requiredStatus)
        if (cacheStructure) {
            val cached = waveStructureChunks[pos]
            if (cached != null && cached.persistedStatus.isOrAfter(requiredStatus)) return cached
        }
        // Only a chunk the chunk system has already completed is used where it stands. Whoever can do without gets nothing
        // for one that is still loading; vanilla waits for it.
        val holder = getVisibleChunkIfPresent(pos)
        val chunk = if (holder == null) null else completed(holder, requiredStatus)
        if (chunk != null) {
            if (cacheStructure) waveStructureChunks.putIfAbsent(pos, chunk)
            return chunk
        }
        if (!load) return null
        if (Attempt.isRunning()) throw notThere(ChunkPos(chunkX, chunkZ), requiredStatus)
        // Only the server thread can load it, and that waits for the wave to end.
        check(!inWave) { "part of a wave needs the chunk at $chunkX, $chunkZ ($requiredStatus), which is not loaded, but is no attempt" }
        return awaitChunk(chunkX, chunkZ, requiredStatus)
    }

    /** What ends the running [Attempt]. */
    private fun notThere(pos: ChunkPos, status: ChunkStatus): NotThere {
        val event = ChunkMissEvent()
        if (event.shouldCommit()) {
            event.x = pos.x()
            event.z = pos.z()
            event.status = status.toString()
            event.commit()
        }
        val area = Arrivals.Area(if (status === ChunkStatus.FULL) MISSED_RADIUS else 0, status)
        // For a tick the chunk only has to load: nothing in it ticks, and it goes again soon. A search needs all of its chunks at once.
        val type = if (Arrivals.isSearching()) TicketType.PORTAL else TicketType.PLAYER_SPAWN
        return Attempt.end { Arrivals.load(this, pos, area, type) }
    }

    /** Vanilla's lookup: when the chunk is not there, the server does nothing but load it. */
    private fun awaitChunk(chunkX: Int, chunkZ: Int, status: ChunkStatus): ChunkAccess? {
        val event = ChunkWaitEvent()
        event.begin()
        try {
            return super.getChunk(chunkX, chunkZ, status, true)
        } finally {
            event.end()
            if (event.shouldCommit()) {
                event.x = chunkX
                event.z = chunkZ
                event.status = status.toString()
                event.commit()
            }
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

    /** Loads the chunk at packed [pos] up to [status] and keeps it for a while; does not wait. Server thread. */
    fun loadForAWhile(pos: Long, status: ChunkStatus) =
        addTicket(Ticket(TicketType.PORTAL, ChunkLevel.byStatus(status)), ChunkPos.unpack(pos))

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

    /** Packed positions of the published full chunks, for diagnostics and live checks. */
    fun loadedChunkPositions(): LongArray = loadedChunks.keySetLong()

    /** A full chunk without the shared four-entry vanilla cache, which is unsafe across threads. */
    override fun getChunkNow(chunkX: Int, chunkZ: Int): LevelChunk? =
        loadedChunks[ChunkPos.pack(chunkX, chunkZ)]

    /** Packed-position overload for callers that already hold the packed chunk key. */
    fun getChunkNow(pos: Long): LevelChunk? = loadedChunks[pos]

    /** Chunks that are still loading count, as in vanilla, but not while the levels tick: who asks reads a block there next. */
    override fun hasChunk(chunkX: Int, chunkZ: Int): Boolean {
        if (loadedChunks[ChunkPos.pack(chunkX, chunkZ)] != null) return true
        return !CurrentWave.isInWave() && !Attempt.isInFrame() && super.hasChunk(chunkX, chunkZ)
    }

    /** Whether every chunk within a block of [box] is loaded. */
    fun isLoaded(box: AABB): Boolean = !anyChunk(box) { x, z -> getChunkNow(x, z) == null }

    /** Whether a chunk within a block of [box] is on its way. One that nothing loads does not count: it never comes. */
    fun isLoading(box: AABB): Boolean = anyChunk(box) { x, z -> getChunkNow(x, z) == null && super.hasChunk(x, z) }

    private inline fun anyChunk(box: AABB, test: (Int, Int) -> Boolean): Boolean {
        val lastX = SectionPos.blockToSectionCoord(Mth.floor(box.maxX + 1))
        val lastZ = SectionPos.blockToSectionCoord(Mth.floor(box.maxZ + 1))
        for (x in SectionPos.blockToSectionCoord(Mth.floor(box.minX - 1))..lastX) {
            for (z in SectionPos.blockToSectionCoord(Mth.floor(box.minZ - 1))..lastZ) {
                if (test(x, z)) return true
            }
        }
        return false
    }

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
            endStructureWave()
            synchronized(loadedChunks) {
                loadedChunks.clear()
                tickingChunks.clear()
            }
        }
    }

    private companion object {
        const val ASYNC_CHUNK_RETRIES = 3

        /** Around a full chunk that an [Attempt] lacks: what it reads next is mostly in a neighbour. */
        const val MISSED_RADIUS = 1

        fun isStructureStatus(status: ChunkStatus): Boolean =
            status === ChunkStatus.STRUCTURE_STARTS || status === ChunkStatus.STRUCTURE_REFERENCES

        /** Minecraft owns this shared executor; only its identity is compared. */
        fun isMinecraftMainWorker(thread: Thread): Boolean =
            thread is ForkJoinWorkerThread && thread.pool === Util.backgroundExecutor().service()
    }
}
