package com.synsenetwork.vanadium.chunk

import com.synsenetwork.vanadium.Vanadium
import java.util.Locale
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.PortalProcessor
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.dimension.DimensionType
import net.minecraft.world.level.portal.TeleportTransition

/**
 * Runs Nether portal destination POI searches and destination chunk preloading off the server thread
 * (`asyncPortals`) on [AsyncLocator]'s `LocateThread` pool. The entity stays in the portal until the
 * search finishes, and stepping out of the portal (or disconnecting/removal) cancels the search immediately.
 */
object AsyncPortal {
    private const val PRELOAD_CHUNK_RADIUS = 1

    /** Per-thread one-shot handoff from [resolveTransition] into `NetherPortalBlockMixin.getExitPortal`. */
    private val precomputedPortal = ThreadLocal<Optional<BlockPos>?>()

    private val completedSearches = AtomicLong()
    private val cancelledSearches = AtomicLong()

    /** Diagnostics and live-check counters. */
    @JvmStatic
    fun completedCount(): Long = completedSearches.get()

    @JvmStatic
    fun cancelledCount(): Long = cancelledSearches.get()

    /** In-flight portal destination search attached to one entity. */
    class PendingSearch(
        @JvmField val originLevel: ServerLevel,
        @JvmField val destLevel: ServerLevel,
        @JvmField val processor: PortalProcessor,
        val exitPos: BlockPos,
        val isNether: Boolean,
    ) {
        private val cancelledFlag = AtomicBoolean(false)

        @Volatile
        var done: Boolean = false
            internal set

        @Volatile
        var failed: Boolean = false
            internal set

        @Volatile
        var result: Optional<BlockPos> = Optional.empty()
            internal set

        fun isCancelled(): Boolean = cancelledFlag.get()

        fun isDone(): Boolean = done

        fun hasFailed(): Boolean = failed

        fun cancel(reason: String) {
            if (cancelledFlag.compareAndSet(false, true)) {
                cancelledSearches.incrementAndGet()
                Vanadium.LOGGER.info("Async portal search (→ {}) cancelled ({})", destLevel.dimension().identifier(), reason)
            }
        }
    }

    @JvmStatic
    fun isEnabled(): Boolean = Vanadium.config.enabled && Vanadium.config.asyncPortals && AsyncLocator.isPoolRunning()

    /**
     * Starts an off-thread Nether portal search and destination chunk preload for [entity].
     * Returns `null` if the transition should stay on vanilla's synchronous path (invalid destination,
     * disallowed portal entry, or pool unavailable).
     */
    @JvmStatic
    fun startSearch(originLevel: ServerLevel, entity: Entity, processor: PortalProcessor): PendingSearch? {
        if (!isEnabled()) return null
        val destKey = if (originLevel.dimension() === Level.NETHER) Level.OVERWORLD else Level.NETHER
        val destLevel = originLevel.server.getLevel(destKey) ?: return null
        if (!originLevel.isAllowedToEnterPortal(destLevel)) return null
        if (destLevel.dimension() !== originLevel.dimension() && !entity.canTeleport(originLevel, destLevel)) return null

        val isNether = destLevel.dimension() === Level.NETHER
        val worldBorder = destLevel.worldBorder
        val scale = DimensionType.getTeleportationScale(originLevel.dimensionType(), destLevel.dimensionType())
        val exitPos = worldBorder.clampToBounds(entity.x * scale, entity.y, entity.z * scale)
        val spectator = entity.isSpectator
        val pending = PendingSearch(originLevel, destLevel, processor, exitPos, isNether)

        val submitted = AsyncLocator.submitOnLocatePool(
            server = originLevel.server,
            isCancelled = { pending.isCancelled() },
            work = {
                val start = System.nanoTime()
                if (pending.isCancelled()) return@submitOnLocatePool
                val found = destLevel.portalForcer.findClosestPortalPosition(exitPos, isNether, worldBorder)
                if (pending.isCancelled()) return@submitOnLocatePool
                // Preload destination chunks off-thread so getLargestRectangleAround / createPortal / teleport
                // never block the server thread when the transition executes.
                val preloadCenter = if (found.isPresent) found.get() else if (!spectator) exitPos else null
                if (preloadCenter != null) {
                    preloadChunks(destLevel, preloadCenter, pending)
                }
                if (pending.isCancelled()) return@submitOnLocatePool
                pending.result = found
                pending.done = true
                completedSearches.incrementAndGet()
                val elapsedMs = "%.1f".format(Locale.ROOT, (System.nanoTime() - start) / 1e6)
                val outcome = if (found.isPresent) "found" else "create"
                Vanadium.LOGGER.info(
                    "Async portal search (→ {}) took {} ms ({}) on {}",
                    destLevel.dimension().identifier(),
                    elapsedMs,
                    outcome,
                    Thread.currentThread().name,
                )
            },
            onError = { error ->
                Vanadium.LOGGER.warn("Async portal search failed; falling back to synchronous portal search", error)
                pending.failed = true
                pending.done = true
            },
        )
        return if (submitted) pending else null
    }

    /**
     * Completes a finished [pending] search on the server thread by feeding its precomputed portal position
     * into vanilla `NetherPortalBlock.getPortalDestination`, preserving all vanilla frame-measuring, portal
     * creation, ticket placement and relative-offset logic.
     */
    @JvmStatic
    fun resolveTransition(pending: PendingSearch, originLevel: ServerLevel, entity: Entity): TeleportTransition? {
        if (pending.hasFailed()) {
            return pending.processor.getPortalDestination(originLevel, entity)
        }
        precomputedPortal.set(pending.result)
        return try {
            pending.processor.getPortalDestination(originLevel, entity)
        } finally {
            precomputedPortal.remove()
        }
    }

    /** Consumed once by `NetherPortalBlockMixin` inside [resolveTransition]. */
    @JvmStatic
    fun consumePrecomputed(): Optional<BlockPos>? {
        val result = precomputedPortal.get() ?: return null
        precomputedPortal.remove()
        return result
    }

    private fun preloadChunks(level: ServerLevel, center: BlockPos, pending: PendingSearch) {
        val cache = level.chunkSource
        if (cache is ParallelChunkCache) {
            cache.preloadPortalChunks(ChunkPos.containing(center), PRELOAD_CHUNK_RADIUS) { pending.isCancelled() }
            return
        }
        val cx = center.x shr 4
        val cz = center.z shr 4
        for (dx in -PRELOAD_CHUNK_RADIUS..PRELOAD_CHUNK_RADIUS) {
            for (dz in -PRELOAD_CHUNK_RADIUS..PRELOAD_CHUNK_RADIUS) {
                if (pending.isCancelled()) return
                level.getChunk(cx + dx, cz + dz, ChunkStatus.FULL, true)
            }
        }
    }
}
