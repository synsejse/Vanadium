package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.entity.PlayerPositions
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.Turns
import java.util.function.BooleanSupplier
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.CrashReport
import net.minecraft.ReportedException
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Util
import net.minecraft.util.debug.DebugSubscriptions
import net.minecraft.world.clock.ClockTimeMarkers
import net.minecraft.world.level.Level
import net.minecraft.world.level.gamerules.GameRules

/**
 * The levels' part of a server tick, for all of them together: every step runs once, for every level, and ends before
 * the next one starts. The steps are those of vanilla's `ServerLevel.tick`, in its order; vanilla ticks one level after
 * the other instead, which would gather the workers several times per level.
 *
 * A frame has a limited time (`carryOver`), of which each stage gets its part ([timeFor]). Work that can wait and does
 * not fit in is left for the next frame, which begins with it: mobs, block entities, chunk ticks and spawning take
 * turns, scheduled ticks stay queued in their order. Players always tick, so a load that would slow the whole server
 * down slows down only what makes it.
 *
 * One per server, on its thread. With Vanadium disabled vanilla's own loop runs and this keeps no state ([stop]).
 */
class Frame(private val server: MinecraftServer, private val scheduler: TickScheduler, interactions: Interactions) {
    val entities = EntityStage(server, scheduler, interactions)
    private val scheduledTicks = ScheduledTickStage(scheduler)

    /** What every level's [BlockEntityStage] queues. */
    val blockEntities = RegionGrid(Stage.BLOCK_ENTITY)
    val blockEntityTurns = Turns(500)

    /** The running frame's time, in [System.nanoTime]; without a limit it ends at [Long.MAX_VALUE]. */
    private var begins = 0L
    private var ends = Long.MAX_VALUE

    /** Which level goes first where they do not share a wave. The first has the most time. */
    private var turn = 0

    fun run(haveTime: BooleanSupplier) {
        scheduler.setIsolation(Vanadium.config().isolation)
        val levels = server.allLevels.toList()
        val rate = server.tickRateManager()
        val runs = rate.runsNormally()
        begins = System.nanoTime()
        // Measured from when the tick should end, not from now: after a long tick the next ones are short.
        if (Vanadium.config().carryOver && runs && !rate.isSprinting) {
            ends = begins + server.nextTickTime - Util.getNanos() - (rate.nanosecondsPerTick() * AFTER_FRAME).toLong()
        }
        try {
            Attempt.inFrame { run(levels, runs, haveTime) }
        } finally {
            ends = Long.MAX_VALUE
            for (level in levels) (level as PlayerPositionsAccess).`vanadium$setPlayerPositions`(null)
        }
    }

    /** For what the next steps ask about players. */
    private fun locatePlayers(levels: List<ServerLevel>) {
        if (!Vanadium.config().fastPaths) return
        for (level in levels) (level as PlayerPositionsAccess).`vanadium$setPlayerPositions`(PlayerPositions(level.players()))
    }

    /**
     * How long the stage about to begin may take: until its [part] of the frame is over, or, when it begins late, at
     * least that part's minimum.
     */
    fun timeFor(part: Part): Long {
        if (ends == Long.MAX_VALUE) return Long.MAX_VALUE
        val until = begins + ((ends - begins) * part.end).toLong()
        return maxOf(until - System.nanoTime(), part.leastNanos)
    }

    /**
     * A stage's part of the frame: when it should be over, as a share of the frame, and the time it gets even if earlier
     * stages used it up. What a stage does not need is left to those after it.
     */
    enum class Part(internal val end: Double, internal val leastNanos: Long) {
        BLOCK_TICKS(0.15, 1_000_000),
        FLUID_TICKS(0.30, 1_000_000),
        SPAWNING(0.40, 1_000_000),
        CHUNK_TICKS(0.50, 1_000_000),
        ENTITIES(0.90, 8_000_000),
        BLOCK_ENTITIES(1.0, 3_000_000),
    }

    private fun run(levels: List<ServerLevel>, runs: Boolean, haveTime: BooleanSupplier) {
        step("level starts") {
            forEach(levels) { level ->
                level.handlingTick = true
                ServerTickEvents.START_LEVEL_TICK.invoker().onStartTick(level)
                start(level, runs)
            }
        }
        val inTurn = List(levels.size) { levels[(turn + it) % levels.size] }
        turn = (turn + 1) % levels.size
        if (runs) step("scheduled ticks") {
            scheduledTicks.runBlocks(inTurn, timeFor(Part.BLOCK_TICKS))
            scheduledTicks.runFluids(inTurn, timeFor(Part.FLUID_TICKS))
        }
        step("chunks") {
            locatePlayers(levels)
            forEach(inTurn) { level -> tickChunks(level, runs, haveTime) }
        }
        step("entities") {
            locatePlayers(levels)
            entities.run(runs, timeFor(Part.ENTITIES))
        }
        step("block entities") { tickBlockEntities(levels) }
        step("level ends") {
            forEach(levels) { level ->
                finish(level)
                ServerTickEvents.END_LEVEL_TICK.invoker().onEndTick(level)
            }
        }
    }

    /** Vanadium is disabled: [run] starts afresh when it is enabled again. */
    fun stop() = entities.tasks.stop()

    /** World border, weather, sleep, sky brightness and time. */
    private fun start(level: ServerLevel, runs: Boolean) {
        level.environmentAttributes().invalidateTickCache()
        if (runs) {
            level.worldBorder.tick()
            level.advanceWeatherCycle()
        }
        val rules = level.gameRules
        val sleepPercentage = rules.get(GameRules.PLAYERS_SLEEPING_PERCENTAGE)
        val sleep = level.sleepStatus
        if (sleep.areEnoughSleeping(sleepPercentage) && sleep.areEnoughDeepSleeping(sleepPercentage, level.players())) {
            val clock = level.dimensionType().defaultClock()
            if (rules.get(GameRules.ADVANCE_TIME) && clock.isPresent) {
                server.clockManager().moveToTimeMarker(clock.get(), ClockTimeMarkers.WAKE_UP_FROM_SLEEP)
            }
            level.wakeUpAllPlayers()
            if (rules.get(GameRules.ADVANCE_WEATHER) && level.isRaining) level.resetWeatherCycle()
        }
        level.updateSkyBrightness()
        if (runs) level.tickTime()
    }

    /** Raids, the chunk system with spawning and chunk ticks ([ChunkStage]), block events and the dragon fight. */
    private fun tickChunks(level: ServerLevel, runs: Boolean, haveTime: BooleanSupplier) {
        if (runs) level.raids.tick(level)
        level.chunkSource.tick(haveTime, true)
        if (runs) level.runBlockEvents()
        level.handlingTick = false
        if (level.chunkSource.hasActiveTickets()) level.resetEmptyTime()
        if (!runs) return
        level.emptyTime++
        if (ticksEntities(level)) level.dragonFight?.tick()
    }

    private fun tickBlockEntities(levels: List<ServerLevel>) {
        val began = System.nanoTime()
        blockEntityTurns.begin(timeFor(Part.BLOCK_ENTITIES))
        scheduler.begin(blockEntities)
        forEach(levels) { level ->
            if (ticksEntities(level)) {
                blockEntities.selectWorld(level.dimension().identifier().toString())
                level.tickBlockEntities()
            }
        }
        scheduler.run(blockEntities)
        blockEntityTurns.end(System.nanoTime() - began)
        scheduler.profile()?.recordCarriedOver(Stage.BLOCK_ENTITY, blockEntityTurns.waiting().toLong())
    }

    /** Entities that came and went, and what debug clients subscribe to. */
    private fun finish(level: ServerLevel) {
        level.entityManager.tick()
        val debug = level.debugSynchronizers()
        if (debug.hasAnySubscriberFor(DebugSubscriptions.NEIGHBOR_UPDATES)) {
            level.neighborUpdater.setDebugListener { pos ->
                debug.broadcastEventToTracking(pos, DebugSubscriptions.NEIGHBOR_UPDATES, pos)
            }
        } else {
            level.neighborUpdater.setDebugListener(null)
        }
        debug.tick(server.debugSubscribers())
        level.chunkSource.randomState().garbageCollect()
    }

    private inline fun step(name: String, action: () -> Unit) {
        val profile = scheduler.profile()
        val began = if (profile != null) System.nanoTime() else 0L
        action()
        profile?.recordPhase(name, System.nanoTime() - began)
    }

    private inline fun forEach(levels: List<ServerLevel>, action: (ServerLevel) -> Unit) {
        for (level in levels) {
            try {
                action(level)
            } catch (failure: Throwable) {
                throw failed(level, failure)
            }
        }
    }

    companion object {
        /** Vanilla stops ticking a level's entities and block entities this long after its last chunk ticket went. */
        private const val EMPTY_LEVEL_TICKS = 300

        /**
         * The share of a tick kept free after the frame, for tracking and sending what happened, and for what the server
         * does while it waits: player input, chunk loading and saving.
         */
        private const val AFTER_FRAME = 0.3

        fun ticksEntities(level: ServerLevel): Boolean = level.emptyTime < EMPTY_LEVEL_TICKS

        /** What to throw when something in [level] fails: vanilla's crash report, which names the level. Any thread. */
        @JvmStatic
        fun failed(level: Level, failure: Throwable): ReportedException {
            // A wave wraps what its tasks throw, and the server writes the innermost report.
            val reported = generateSequence(failure) { it.cause }.lastOrNull { it is ReportedException }
            val report = CrashReport.forThrowable(reported ?: failure, "Exception ticking world")
            level.fillReportDetails(report)
            return ReportedException(report)
        }
    }
}
