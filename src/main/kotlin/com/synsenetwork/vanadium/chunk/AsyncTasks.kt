package com.synsenetwork.vanadium.chunk

import com.synsenetwork.vanadium.Vanadium
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import java.util.function.Supplier
import net.minecraft.advancements.triggers.CriteriaTriggers
import net.minecraft.core.BlockPos
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.stats.Stats
import net.minecraft.tags.StructureTags
import net.minecraft.util.Mth
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.projectile.EyeOfEnder
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.MapItem
import net.minecraft.world.level.gameevent.GameEvent
import net.minecraft.world.level.saveddata.maps.MapDecorationType
import net.minecraft.world.level.saveddata.maps.MapId
import net.minecraft.world.level.saveddata.maps.MapItemSavedData
import net.minecraft.world.phys.Vec3

/**
 * Bounded pool of daemon [AsyncTaskThread]s for off-thread world searches (structures, biomes, POIs,
 * explorer maps, Eyes of Ender, dolphin treasure, and Nether portals). Chunk-status requests from an
 * [AsyncTaskThread] are handled non-blockingly by [ParallelChunkCache.getChunk] so the server thread
 * never enters `managedBlock`.
 */
object AsyncTasks {
    private const val KEEP_ALIVE_SECONDS = 60L
    private const val SHUTDOWN_WAIT_SECONDS = 5L
    private const val MAX_THREADS = 4

    /** Marker thread subclass so [ParallelChunkCache.getChunk] recognizes async-task callers in one instanceof check. */
    internal class AsyncTaskThread(target: Runnable, name: String) : Thread(target, name) {
        init {
            isDaemon = true
        }
    }

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    @Volatile
    private var shuttingDown = false

    private val threadIds = AtomicInteger()
    private val inFlight = AtomicInteger()

    @JvmStatic
    fun isAsyncTaskThread(): Boolean = Thread.currentThread() is AsyncTaskThread

    @JvmStatic
    fun isShuttingDown(): Boolean = shuttingDown

    @JvmStatic
    fun isLocateEnabled(): Boolean = Vanadium.config.enabled && Vanadium.config.asyncLocate && executor != null && !shuttingDown

    /** Whether the shared async task pool is running (used by [AsyncPortal] and locate callers). */
    internal fun isPoolRunning(): Boolean = executor != null && !shuttingDown

    /** Runs background work on the shared [AsyncTaskThread] pool so chunk lookups stay non-blocking. */
    internal fun submitTask(
        server: MinecraftServer,
        isCancelled: () -> Boolean,
        work: () -> Unit,
        onError: (Throwable) -> Unit,
    ): Boolean {
        val pool = executor ?: return false
        inFlight.incrementAndGet()
        val submitted = submit(
            pool,
            isCancelled = { shuttingDown || server.isStopped || isCancelled() },
            work = work,
            onResult = {},
            onError = onError,
            onFinally = { inFlight.decrementAndGet() },
        )
        if (!submitted) inFlight.decrementAndGet()
        return submitted
    }

    /** Number of async tasks currently queued or executing (diagnostics and live tests). */
    @JvmStatic
    fun activeCount(): Int = inFlight.get()

    /** Starts the per-server async task pool; called from `SERVER_STARTING`. */
    fun start(workers: Int) {
        shutdown()
        shuttingDown = false
        val threads = (workers / 4).coerceIn(1, MAX_THREADS)
        val pool = ThreadPoolExecutor(
            threads,
            threads,
            KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { task -> AsyncTaskThread(task, "Vanadium-Async-${threadIds.incrementAndGet()}") }
        pool.allowCoreThreadTimeOut(true)
        executor = pool
    }

    /**
     * Cancels in-flight tasks and interrupts threads blocked on chunk futures. Called on both
     * `SERVER_STOPPING` (before chunks save/unload) and `SERVER_STOPPED` (idempotent).
     */
    fun shutdown() {
        shuttingDown = true
        val pool = executor ?: return
        executor = null
        pool.shutdownNow()
        try {
            if (!pool.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Vanadium.LOGGER.warn("Async task pool did not stop within {}s", SHUTDOWN_WAIT_SECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        inFlight.set(0)
    }

    /**
     * Runs [work] on an [AsyncTaskThread] and invokes [onResult] on the server thread once it finishes.
     * Drops silently if the server stops while running; logs unexpected errors without crashing the server.
     */
    @JvmStatic
    fun <T> locate(server: MinecraftServer, label: String, work: Supplier<T>, onResult: Consumer<T>) {
        val pool = executor ?: return
        inFlight.incrementAndGet()
        val submitted = submit(
            pool,
            isCancelled = { shuttingDown || server.isStopped },
            work = {
                val start = System.nanoTime()
                val result = work.get()
                val elapsedMs = "%.1f".format(Locale.ROOT, (System.nanoTime() - start) / 1e6)
                Vanadium.LOGGER.info("Async locate ({}) took {} ms on {}", label, elapsedMs, Thread.currentThread().name)
                result
            },
            onResult = { result ->
                server.execute {
                    if (!shuttingDown && !server.isStopped) onResult.accept(result)
                }
            },
            onError = { error -> Vanadium.LOGGER.warn("Async locate ({}) failed", label, error) },
            onFinally = { inFlight.decrementAndGet() },
        )
        if (!submitted) inFlight.decrementAndGet()
    }

    /** Seam for unit-testing task lifecycle, cancellation and error isolation without booting Minecraft. */
    internal fun <T> submit(
        pool: ExecutorService,
        isCancelled: () -> Boolean,
        work: () -> T,
        onResult: (T) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
    ): Boolean {
        if (isCancelled()) return false
        try {
            pool.execute {
                try {
                    if (isCancelled()) return@execute
                    val result = work()
                    if (isCancelled() || Thread.currentThread().isInterrupted) return@execute
                    onResult(result)
                } catch (_: CancellationException) {
                    // Expected during server shutdown.
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (t: Throwable) {
                    if (!isCancelled()) onError(t)
                } finally {
                    onFinally()
                }
            }
            return true
        } catch (_: RuntimeException) {
            // RejectedExecutionException when racing with shutdown().
            return false
        }
    }

    /** Per-thread one-shot handoff so [prepareExplorationMap] can reuse vanilla `MapItem.renderBiomePreviewMap` off-thread. */
    private val previewTarget = ThreadLocal<MapItemSavedData?>()

    /** Prepared off-thread explorer-map payload ready to install on the server thread. */
    class PreparedExplorationMap(val pos: BlockPos, val savedData: MapItemSavedData)

    /**
     * Runs the structure lookup AND renders the 128×128 biome preview onto a fresh [MapItemSavedData]
     * on an [AsyncTaskThread], leaving only cheap map-data installation for the server thread.
     */
    @JvmStatic
    fun prepareExplorationMap(
        level: ServerLevel,
        found: BlockPos?,
        zoom: Byte,
    ): PreparedExplorationMap? {
        if (found == null) return null
        val fresh = MapItemSavedData.createFresh(
            found.x.toDouble(),
            found.z.toDouble(),
            zoom,
            true,
            true,
            level.dimension(),
        )
        previewTarget.set(fresh)
        try {
            MapItem.renderBiomePreviewMap(level, ItemStack.EMPTY)
        } finally {
            previewTarget.remove()
        }
        return PreparedExplorationMap(found, fresh)
    }

    /** Consumed once by `MapItemMixin` inside [prepareExplorationMap]. */
    @JvmStatic
    fun consumePreviewTarget(): MapItemSavedData? {
        val data = previewTarget.get() ?: return null
        previewTarget.remove()
        return data
    }

    /**
     * Installs the pre-rendered [prepared] explorer map onto its pre-allocated [mapId] back on the server thread.
     * Updating the shared [MapId] with the fresh [MapItemSavedData] updates both the original [stack] and any copy
     * a player already took (for example, bought from a cartographer trade) before the search finished.
     */
    @JvmStatic
    fun completeExplorationMap(
        level: ServerLevel,
        stack: ItemStack,
        mapId: MapId,
        prepared: PreparedExplorationMap?,
        mapDecoration: Holder<MapDecorationType>,
    ) {
        if (prepared == null) {
            // Match vanilla when no structure is found: leave the uncopied stack without a map ID.
            if (!stack.isEmpty && mapId == stack.get(DataComponents.MAP_ID)) {
                stack.remove(DataComponents.MAP_ID)
            }
            return
        }
        val found = prepared.pos
        val fresh = prepared.savedData
        level.setMapData(mapId, fresh)
        // Store the target icon directly in the saved data so copies that already left the original stack show it too.
        fresh.addDecoration(mapDecoration, level, "+", found.x.toDouble(), found.z.toDouble(), 180.0, null)
        if (!stack.isEmpty && mapId == stack.get(DataComponents.MAP_ID)) {
            MapItemSavedData.addTargetDecoration(stack, found, "+", mapDecoration)
        }
    }

    /**
     * Fast check for whether [level] can generate any Eye-of-Ender target (for example, false in the Nether and End),
     * so vanilla's immediate `CONSUME` return is preserved without dispatching an async search.
     */
    @JvmStatic
    fun hasEyeOfEnderPlacements(level: ServerLevel): Boolean {
        if (!level.server.worldGenSettings.options().generateStructures()) return false
        val structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE)
        val targets = structures.get(StructureTags.EYE_OF_ENDER_LOCATED).orElse(null) ?: return false
        val state = level.chunkSource.generatorState
        for (structure in targets) {
            if (state.getPlacementsForStructure(structure).isNotEmpty()) return true
        }
        return false
    }

    /** Completes an Eye of Ender throw on the server thread once the stronghold position is resolved. */
    @JvmStatic
    fun launchEyeOfEnder(level: ServerLevel, player: Player, stack: ItemStack, found: BlockPos?) {
        if (found == null || player.isRemoved || player.level() !== level) return
        if (!player.hasInfiniteMaterials() && (stack.isEmpty || !stack.`is`(Items.ENDER_EYE))) return
        val eye = EyeOfEnder(level, player.x, player.getY(0.5), player.z)
        eye.setItem(stack.copyWithCount(1))
        eye.signalTo(Vec3.atLowerCornerOf(found))
        level.gameEvent(GameEvent.PROJECTILE_SHOOT, eye.position(), GameEvent.Context.of(player))
        level.addFreshEntity(eye)
        if (player is ServerPlayer) {
            CriteriaTriggers.USED_ENDER_EYE.trigger(player, found)
        }
        val pitch = Mth.lerp(level.random.nextFloat(), 0.33f, 0.5f)
        level.playSound(null, player.x, player.y, player.z, SoundEvents.ENDER_EYE_LAUNCH, SoundSource.NEUTRAL, 1.0f, pitch)
        stack.consume(1, player)
        player.awardStat(Stats.ITEM_USED.get(Items.ENDER_EYE))
    }
}
