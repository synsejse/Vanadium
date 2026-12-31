package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.Pace
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import java.util.function.BiConsumer
import java.util.function.Consumer
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.CommandBlock
import net.minecraft.world.ticks.LevelTicks
import net.minecraft.world.ticks.ScheduledTick

/**
 * The SCHEDULED_TICK stage: every level's due block ticks as one wave, then their due fluid ticks as another
 * (`ServerLevel.tick`'s two `LevelTicks.tick` calls).
 *
 * Due ticks are collected under the `LevelTicks` monitor on the server thread and run after it is released, using
 * reusable [Task]s so steady waves allocate no per-tick closures. Each task claims its tick lock-free in
 * `LevelTicksMixin` (`clearArea` may cancel it meanwhile), and pending and executed ticks stay visible to
 * `willTickThisTick`/`copyArea` until the wave finishes, as during vanilla's drain.
 *
 * Command blocks reach any place and any player, so they run after the wave, on the server thread and in vanilla's order. They
 * wait for the chunks they need: a chain that started over would run its first commands twice.
 */
class ScheduledTickStage(private val scheduler: TickScheduler) {
    /** One level's ticks of one kind, and what runs those due at [time]. */
    class Source<T : Any>(val level: ServerLevel, val ticks: LevelTicks<T>, val time: Long, val ticker: BiConsumer<BlockPos, T>)

    private val grid = RegionGrid(Stage.SCHEDULED_TICK)
    private val tasks = ArrayList<Task>()
    private val commands = ArrayList<Task>()
    private val blockPace = Pace(LEAST_TICKS)
    private val fluidPace = Pace(LEAST_TICKS)

    /** Runs due block ticks for about [nanos], [Long.MAX_VALUE] for all of them. The first of [levels] has the most time. */
    fun runBlocks(levels: List<ServerLevel>, nanos: Long) =
        runDue(levels.filterNot { it.isDebug }.map { Source(it, it.blockTicks, it.gameTime, it::tickBlock) }, blockPace, nanos)

    fun runFluids(levels: List<ServerLevel>, nanos: Long) =
        runDue(levels.filterNot { it.isDebug }.map { Source(it, it.fluidTicks, it.gameTime, it::tickFluid) }, fluidPace, nanos)

    internal fun <T : Any> runDue(sources: List<Source<T>>, pace: Pace, nanos: Long) {
        if (!Vanadium.config().parallelScheduledTicks) {
            for (source in sources) source.ticks.tick(source.time, MAX_TICKS, source.ticker)
            return
        }
        val began = System.nanoTime()
        val room = pace.fit(nanos)
        scheduler.begin(grid)
        var used = 0
        try {
            for (source in sources) {
                grid.selectWorld(source.level.dimension().identifier().toString())
                val ticks = access(source)
                val limit = (room - used).coerceIn(LEAST_TICKS, MAX_TICKS)
                val due = ticks.`vanadium$collect`(source.time, limit)
                for (index in due.indices) {
                    if (used == tasks.size) tasks.add(Task())
                    val task = tasks[used++]
                    val tick = due[index]
                    task.set(source, tick, index)
                    if (tick.type() is CommandBlock) {
                        commands.add(task)
                    } else {
                        grid.enqueue(tick.pos().x shr 4, tick.pos().z shr 4, task)
                    }
                }
                if (due.size == limit) scheduler.profile()?.recordCarriedOver(Stage.SCHEDULED_TICK, ticks.`vanadium$countDue`(source.time))
            }
            scheduler.run(grid)
            for (task in commands) task.runWaiting()
            pace.ran(used, System.nanoTime() - began)
        } finally {
            commands.clear()
            for (i in 0 until used) tasks[i].clear()
            for (source in sources) access(source).`vanadium$finish`()
        }
    }

    private class Task : Runnable {
        private var source: Source<Any>? = null
        private var tick: ScheduledTick<Any>? = null
        private var index = 0

        @Suppress("UNCHECKED_CAST")
        fun <T : Any> set(source: Source<T>, tick: ScheduledTick<T>, index: Int) {
            this.source = source as Source<Any>
            this.tick = tick as ScheduledTick<Any>
            this.index = index
        }

        fun clear() {
            source = null
            tick = null
        }

        override fun run() = claimed { source, tick ->
            if (!Attempt.tick(TICK, this)) {
                source.ticks.schedule(ScheduledTick(tick.type(), tick.pos(), source.time + 1, tick.priority(), tick.subTickOrder()))
            }
        }

        fun runWaiting() = claimed { _, _ -> Attempt.waiting { TICK.accept(this) } }

        private inline fun claimed(run: (Source<Any>, ScheduledTick<Any>) -> Unit) {
            val source = source!!
            if (!access(source).`vanadium$claim`(index)) return
            try {
                run(source, tick!!)
            } catch (failure: Throwable) {
                throw Frame.failed(source.level, failure)
            }
        }

        private companion object {
            val TICK = Consumer<Task> { it.source!!.ticker.accept(it.tick!!.pos(), it.tick!!.type()) }
        }
    }

    private companion object {
        /** LevelTicksMixin adds the interface to the class after compilation, with the same type parameter. */
        @Suppress("UNCHECKED_CAST")
        fun <T : Any> access(source: Source<T>) = source.ticks as ScheduledTickAccess<T>

        /** Vanilla's limit per level and kind. The rest stays queued, in its order. */
        const val MAX_TICKS = 65_536

        /** Run in every level however little time there is. */
        const val LEAST_TICKS = 500
    }
}
