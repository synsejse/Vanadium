package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.tick.Stage
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.CrashReport
import net.minecraft.ReportedException
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel

/**
 * Experimental coordinated multi-dimension ticking (`parallelDimensions`).
 *
 * All server-thread-only work (Fabric lifecycle events, weather, sleep, C2ME chunk-system ticks,
 * serial entities including cross-dimension portals, entity manager) stays on the real server thread,
 * while the heavy parallelizable stages (`SCHEDULED_TICK`, `ENTITY`, `BLOCK_ENTITY`) are combined
 * across all active dimensions into single waves on Vanadium's shared worker pool.
 *
 * When fewer than two dimensions are active or the server is frozen, returns false so vanilla's
 * sequential per-level loop runs untouched.
 */
object ParallelDimensions {
    /** While true, `LevelMixin` skips per-level `BLOCK_ENTITY` runs so all dimensions execute in one combined wave. */
    @JvmField
    var deferBlockEntityRun = false

    private val batchedTicks = AtomicLong()

    /** Number of server ticks dispatched through the combined multi-dimension path; for diagnostics and tests. */
    val multiDimensionTicks: Long get() = batchedTicks.get()

    @JvmStatic
    fun tickIfMulti(
        server: MinecraftServer,
        levels: Iterable<ServerLevel>,
        shouldKeepTicking: BooleanSupplier,
    ): Boolean {
        val config = Vanadium.config
        if (!config.enabled || !config.parallelDimensions || !server.tickRateManager().runsNormally()) return false
        val all = ArrayList<ServerLevel>(4)
        var activeCount = 0
        for (level in levels) {
            all.add(level)
            if ((level as DimensionTickAccess).`vanadium$isActiveForParallelTick`()) activeCount++
        }
        if (activeCount < 2) return false
        batchedTicks.incrementAndGet()
        tickAll(all, shouldKeepTicking)
        return true
    }

    private fun tickAll(levels: List<ServerLevel>, shouldKeepTicking: BooleanSupplier) {
        val config = Vanadium.config
        val scheduler = Vanadium.scheduler

        // Phase 1: Fabric START_LEVEL_TICK + weather, world border, sleep, sky brightness, world time.
        for (i in 0 until levels.size) {
            val level = levels[i]
            inWorld(level) {
                ServerTickEvents.START_LEVEL_TICK.invoker().onStartTick(level)
                (level as DimensionTickAccess).`vanadium$tickPreScheduled`()
            }
        }

        // Phase 2: Combined SCHEDULED_TICK waves (block ticks, then fluid ticks) across all dimensions.
        if (config.parallelScheduledTicks) {
            ScheduledTickStage.dispatchMulti(levels, isFluid = false)
            ScheduledTickStage.dispatchMulti(levels, isFluid = true)
        } else {
            for (i in 0 until levels.size) {
                val level = levels[i]
                inWorld(level) { (level as DimensionTickAccess).`vanadium$tickScheduledSerial`() }
            }
        }

        // Phase 3: Raids, chunk source (spawning, random ticks, tracking, unloads), block events, emptyTime, dragon fight.
        val entityLevels = ArrayList<ServerLevel>(levels.size)
        for (i in 0 until levels.size) {
            val level = levels[i]
            inWorld(level) {
                scheduler.setActiveDimension(level.dimension().identifier().toString())
                if ((level as DimensionTickAccess).`vanadium$tickChunksAndEvents`(shouldKeepTicking)) {
                    entityLevels.add(level)
                }
            }
        }

        // Phase 4: Combined flat ENTITY wave across all awake dimensions.
        tickEntitiesMulti(entityLevels)

        // Phase 5: Combined BLOCK_ENTITY region wave across all awake dimensions.
        tickBlockEntitiesMulti(entityLevels)

        // Phase 6: Entity manager, debug synchronizers, random-state GC, Fabric END_LEVEL_TICK.
        for (i in 0 until levels.size) {
            val level = levels[i]
            inWorld(level) {
                scheduler.setActiveDimension(level.dimension().identifier().toString())
                (level as DimensionTickAccess).`vanadium$tickPostBlockEntities`()
                ServerTickEvents.END_LEVEL_TICK.invoker().onEndTick(level)
            }
        }
    }

    private fun tickEntitiesMulti(levels: List<ServerLevel>) {
        if (levels.isEmpty()) return
        val config = Vanadium.config
        val scheduler = Vanadium.scheduler
        if (!config.parallelEntities || levels.size < 2) {
            for (i in 0 until levels.size) {
                val level = levels[i]
                inWorld(level) {
                    scheduler.setActiveDimension(level.dimension().identifier().toString())
                    scheduler.begin(Stage.ENTITY)
                    val access = level as DimensionTickAccess
                    (level as EntityTickAccess).`vanadium$entityStage`().dispatch(access.`vanadium$entityTickConsumer`(), true)
                }
            }
            return
        }
        val dims = ArrayList<String>(levels.size)
        val stages = ArrayList<EntityStage>(levels.size)
        var totalMembers = 0
        var maxLongest = 0.0
        for (i in 0 until levels.size) {
            val level = levels[i]
            dims.add(level.dimension().identifier().toString())
            val stage = (level as EntityTickAccess).`vanadium$entityStage`()
            stages.add(stage)
            totalMembers += stage.prepareForMulti()
            val longest = stage.tasks.longestNanos
            if (longest > maxLongest) maxLongest = longest
        }
        scheduler.beginMulti(Stage.ENTITY, dims)
        val participants = if (totalMembers == 0) 1 else maxOf(1, scheduler.flatParticipants(Stage.ENTITY, totalMembers, maxLongest))
        val order = IntArray(levels.size) { it }
        // Dimensions with costlier entity ticks enqueue first so the longest groups start immediately.
        for (i in 1 until order.size) {
            val idx = order[i]
            val key = stages[idx].tasks.longestNanos
            var j = i - 1
            while (j >= 0 && stages[order[j]].tasks.longestNanos < key) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = idx
        }
        val groups = ArrayList<Runnable>()
        val prepared = ArrayList<EntityStage>(levels.size)
        var completed = false
        try {
            for (k in order.indices) {
                val idx = order[k]
                val level = levels[idx]
                val stage = stages[idx]
                inWorld(level) {
                    val consumer = (level as DimensionTickAccess).`vanadium$entityTickConsumer`()
                    stage.collectMulti(participants, consumer, groups)
                    prepared.add(stage)
                }
            }
            if (groups.isNotEmpty()) {
                scheduler.runFlatMulti(Stage.ENTITY, dims, groups, totalMembers, participants)
            }
            completed = true
        } finally {
            for (i in 0 until prepared.size) prepared[i].finishMulti(completed)
        }
    }

    private fun tickBlockEntitiesMulti(levels: List<ServerLevel>) {
        if (levels.isEmpty()) return
        val config = Vanadium.config
        val scheduler = Vanadium.scheduler
        if (!config.parallelBlockEntities || levels.size < 2) {
            for (i in 0 until levels.size) {
                val level = levels[i]
                inWorld(level) {
                    scheduler.setActiveDimension(level.dimension().identifier().toString())
                    level.tickBlockEntities()
                }
            }
            return
        }
        val dims = ArrayList<String>(levels.size)
        deferBlockEntityRun = true
        try {
            for (i in 0 until levels.size) {
                val level = levels[i]
                val dim = level.dimension().identifier().toString()
                dims.add(dim)
                inWorld(level) {
                    scheduler.setActiveDimension(dim)
                    level.tickBlockEntities()
                }
            }
        } finally {
            deferBlockEntityRun = false
        }
        scheduler.runMulti(Stage.BLOCK_ENTITY, dims)
    }

    private inline fun inWorld(level: ServerLevel, action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            if (t is ReportedException) throw t
            val report = CrashReport.forThrowable(t, "Exception ticking world")
            level.fillReportDetails(report)
            throw ReportedException(report)
        }
    }
}
