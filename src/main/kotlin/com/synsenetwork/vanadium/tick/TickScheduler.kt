package com.synsenetwork.vanadium.tick

import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.config.DeveloperProperties
import com.synsenetwork.vanadium.diagnostics.PreparationEvent
import com.synsenetwork.vanadium.diagnostics.TickProfile
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics
import com.synsenetwork.vanadium.diagnostics.WaveEvent
import java.util.function.LongConsumer
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Runs a tick's stages, each as one wave of the worker pool that ends before the next begins. Tasks of a flat stage
 * may all overlap ([runFlat]). Every other stage's tasks are planned into regions that adapt to where the work is
 * ([RegionGrid]); regions within [isolation] chunks of each other never run at the same time. Server thread only.
 *
 * Each wave involves only as many threads as its estimated work pays for ([participants]); estimates come
 * from the grids for region stages and from measured busy time per task for flat and preparation waves. A flat
 * wave whose longest task is known also gets no more threads than finish the rest of its work while that task
 * runs ([flatParticipants]).
 *
 * Natural spawning waves ([Stage.SPAWNING]) may also be bounded by an experimental [spawnParticipants] ceiling
 * (`-Dvanadium.spawnParticipants`, default `auto`: no bound). The bound lowers the participants the wave is offered
 * and records, never raises them, and does not guarantee that many threads find work; the learned estimates,
 * region plan, spawn-count preparation and every other stage are unchanged.
 *
 * @param participantCostNanos what involving one more thread costs a wave; 0 always uses every worker
 */
class TickScheduler internal constructor(
    private val pool: WorkerPool,
    isolation: Int,
    private val participantCostNanos: Double,
    /** Share of a flat wave's longest task within which the other threads should finish ([flatParticipants]); 0 never bounds. */
    private val criticalPathShare: Double = CRITICAL_PATH_SHARE,
    /**
     * Most participants of a spawning wave, the caller included, on top of [participants]; null adds no bound.
     * Experimental: 1 runs the spawning regions inline on the caller, in plan order.
     */
    val spawnParticipants: Int? = null,
) {
    constructor(pool: WorkerPool, isolation: Int, spawnParticipants: Int? = null) :
        this(pool, isolation, PARTICIPANT_COST_NANOS, CRITICAL_PATH_SHARE, spawnParticipants)

    init {
        require(spawnParticipants == null || spawnParticipants >= 1) {
            "a spawning wave has at least 1 participant (the caller), not $spawnParticipants"
        }
    }

    /** Smoothed busy time per task of flat waves by stage, and per job of preparations by kind; 0 before any. */
    private val flatNanosPerTask = DoubleArray(Stage.entries.size)
    private val preparationNanosPerJob = DoubleArray(PreparationKind.entries.size)

    /** Chunks between work that may run at the same time, 1 to [RegionGrid.MAX_ISOLATION]. Applies from the next wave. */
    var isolation: Int = isolation.coerceIn(1, RegionGrid.MAX_ISOLATION)
        set(value) {
            field = value.coerceIn(1, RegionGrid.MAX_ISOLATION)
        }

    var profile: TickProfile? = null
    var diagnostics: WaveDiagnostics? = null

    val workerCount: Int get() = pool.workerCount

    /**
     * The stage last begun, or null before the first, for the watchdog crash report. A plain write: the watchdog
     * thread may read a stale value, which costs nothing until it fires.
     */
    internal var currentStage: Stage? = null
        private set

    /** [WorkerPool.latestWaveProgress], for the watchdog crash report. */
    internal fun latestWaveProgress(): String = pool.latestWaveProgress()

    /** [spawnParticipants] as results and benchmark arms record it: the limit, or `auto`. */
    val spawnParticipantsLabel: String get() = spawnParticipants?.toString() ?: "auto"

    val detailedDiagnostics: Boolean get() = diagnostics?.detailed == true

    /** Independent preparation jobs only: inputs stay stable and jobs must not enqueue into stage grids. */
    fun prepare(kind: PreparationKind, jobs: List<Runnable>) {
        val recording = profile
        val event = PreparationEvent()
        event.begin()
        val start = if (recording != null) System.nanoTime() else 0
        val participants = participants(jobs.size, preparationNanosPerJob[kind.ordinal] * jobs.size)
        try {
            learn(preparationNanosPerJob, kind.ordinal, pool.runWave(jobs, null, participants), jobs.size)
        } finally {
            recording?.recordPreparation(kind, jobs.size, System.nanoTime() - start)
            if (event.shouldCommit()) {
                event.kind = kind.name
                event.jobs = jobs.size
                event.participants = participants
                event.commit()
            }
        }
    }

    /**
     * Threads worth involving in a wave of [tasks] tasks and about [estimatedNanos] of work, the caller
     * included. With W of work over p participants, each costing c to involve (its share of the wake-up fan-out,
     * claim and barrier traffic, cold caches), the wave takes about W / p + c * p, least at p = sqrt(W / c):
     * each participant's slice is then sqrt(W * c), so larger waves get both more threads and larger slices.
     * Waves too small to pay for a second thread run inline on the caller. Unknown cost (0) uses every worker.
     * The pool gives the slots to its lowest-numbered workers.
     */
    internal fun participants(tasks: Int, estimatedNanos: Double): Int {
        val most = maxOf(1, minOf(pool.workerCount + 1, tasks))
        if (estimatedNanos <= 0.0 || participantCostNanos <= 0.0) return most
        return sqrt(estimatedNanos / participantCostNanos).toInt().coerceIn(1, most)
    }

    /**
     * Threads, the caller included, for a flat wave of [units] work items whose longest task is expected to take
     * [longestNanos] (0 when unknown): [participants], and no more than finish the rest of the wave's work within
     * [criticalPathShare] of that task's time. The wave cannot end before its longest task does; threads beyond
     * those would only add claim traffic and spin through the tail, the time the caller waits for that task.
     */
    fun flatParticipants(stage: Stage, units: Int, longestNanos: Double): Int =
        flatParticipants(units, flatNanosPerTask[stage.ordinal] * units, longestNanos)

    /** [flatParticipants] for a wave of about [estimated] work. */
    internal fun flatParticipants(units: Int, estimated: Double, longestNanos: Double): Int {
        val threads = participants(units, estimated)
        if (longestNanos <= 0.0 || estimated <= 0.0 || criticalPathShare <= 0.0) return threads
        // One thread runs the longest task; the others share the rest.
        val others = ceil(maxOf(0.0, estimated - longestNanos) / (longestNanos * criticalPathShare)).toInt()
        return minOf(threads, maxOf(1, 1 + others))
    }

    /** Feeds a wave's busy time into a per-task estimate. */
    private fun learn(estimates: DoubleArray, slot: Int, busyNanos: Long, tasks: Int) {
        if (busyNanos <= 0 || tasks == 0) return
        val sample = busyNanos.toDouble() / tasks
        val previous = estimates[slot]
        estimates[slot] = if (previous == 0.0) sample else previous + (sample - previous) * COST_SMOOTHING
    }

    /** Starts a region stage's tick: ages [grid]'s idle chunks and drops what a failed wave left in it. */
    fun begin(grid: RegionGrid) {
        currentStage = grid.stage
        grid.beginTick()
    }

    /** Runs the work queued in [grid] as one wave, then clears it. */
    fun run(grid: RegionGrid) {
        val recording = profile
        val start = if (recording != null) System.nanoTime() else 0
        try {
            if (!grid.isEmpty) runWave(grid, recording)
        } finally {
            recording?.recordStage(grid.stage, System.nanoTime() - start)
            grid.endTick()
        }
    }

    /**
     * Runs [tasks] as one wave with no regions or isolation: every task may run beside any other, so each must
     * protect what it shares ([Interactions] for entities). [units] is the work items the tasks run between them
     * (entities, when each task runs a group of them); costs are learned and reported per unit. [participants]
     * defaults to what the estimates pay for; [flatParticipants] also bounds it by the wave's longest task. [homes],
     * if given, says which participant runs which tasks ([WaveHomes]).
     */
    fun runFlat(stage: Stage, tasks: List<Runnable>, units: Int = tasks.size,
                participants: Int = participants(tasks.size, flatNanosPerTask[stage.ordinal] * units), homes: WaveHomes? = null) {
        if (tasks.isEmpty()) return
        currentStage = stage
        val recording = profile
        recording?.recordFlatWave(stage, units)
        val start = if (recording != null) System.nanoTime() else 0
        try {
            var busy = 0L
            runMeasured(stage, tasks = units, regions = 0, participants = participants, isolation = 0, recording = recording) { watch, waitRecorder ->
                val wave = if (watch == null) tasks else watch.wrap(tasks)
                if (stage == Stage.ENTITY) {
                    // Singly: after the deadline exactly the last groups are left to wait (PersistentTickTasks).
                    Interactions.runWave({ busy = pool.runWave(wave, waitRecorder, participants, homes, singly = true) }, pool)
                } else {
                    busy = pool.runWave(wave, waitRecorder, participants, homes)
                }
            }
            learn(flatNanosPerTask, stage.ordinal, busy, units)
            recording?.recordBusy(stage, busy)
        } finally {
            recording?.recordStage(stage, System.nanoTime() - start)
        }
    }

    private fun runWave(grid: RegionGrid, recording: TickProfile?) {
        val stage = grid.stage
        val regions = grid.plan(pool.workerCount + 1, isolation)
        recording?.recordWave(stage, regions)
        var participants = participants(minOf(regions.size, maxOf(1, grid.maxConcurrency)), grid.estimatedNanos)
        val limit = spawnParticipants
        if (stage == Stage.SPAWNING && limit != null) participants = minOf(participants, limit)
        runMeasured(stage, grid.taskCount, regions.size, participants, isolation, recording) { watch, waitRecorder ->
            val start = System.nanoTime()
            val tasks: List<Runnable> = if (watch == null) regions else watch.wrap(regions)
            val durations = grid.durationBuffer(tasks.size)
            var busy = -1L
            try {
                if (regions.size == 1) {
                    val regionStart = System.nanoTime()
                    try {
                        tasks[0].run()
                    } finally {
                        durations[0] = System.nanoTime() - regionStart
                    }
                    return
                }
                if (participants == 1) {
                    var failure: Throwable? = null
                    for (i in tasks.indices) {
                        val regionStart = System.nanoTime()
                        try {
                            tasks[i].run()
                        } catch (t: Throwable) {
                            if (failure == null) failure = t
                        } finally {
                            durations[i] = System.nanoTime() - regionStart
                        }
                    }
                    if (failure != null) throw RuntimeException("Vanadium worker task failed", failure)
                    return
                }
                // Heavy regions pack best by dynamic claiming; cheap ones by dataflow, which never scans.
                val wave = if (grid.nanosPerRegion >= CLAIM_MIN_REGION_NANOS) {
                    ClaimWave(tasks, grid.neighborStart, grid.neighbors, durations)
                } else {
                    grid.dataflow.also {
                        it.reset(
                            tasks,
                            grid.neighborStart,
                            grid.neighbors,
                            grid.colours,
                            grid.inDegree,
                            grid.initialReady,
                            grid.initialReadyCount,
                            durations,
                        )
                    }
                }
                pool.runWave(wave.participants(participants), waitRecorder)
                busy = wave.busyNanos
                val failure = wave.failure
                if (failure != null) throw RuntimeException("Vanadium worker task failed", failure)
            } finally {
                grid.recordWave(if (busy >= 0) busy else System.nanoTime() - start, durations)
                if (recording != null) recording.recordRegions(stage, durations, regions.size)
            }
        }
    }

    /**
     * The bookkeeping every stage wave shares around [body]: the watchdog's watch (null unless wave diagnostics
     * are on), the caller's tail wait for the profile, the wave's capacity and its JFR event. A flat wave has no
     * [regions] and no [isolation] (0).
     */
    private inline fun runMeasured(stage: Stage, tasks: Int, regions: Int, participants: Int, isolation: Int, recording: TickProfile?,
                                   body: (watch: WaveDiagnostics.Watch?, waitRecorder: LongConsumer?) -> Unit) {
        val waitRecorder = if (recording != null) LongConsumer { nanos -> recording.recordWait(stage, nanos) } else null
        val event = WaveEvent()
        event.begin()
        val start = System.nanoTime()
        val watch = diagnostics?.watch(stage, isolation)
        try {
            body(watch, waitRecorder)
        } finally {
            watch?.close()
            recording?.recordWaveCapacity(stage, System.nanoTime() - start, participants)
            if (event.shouldCommit()) {
                event.stage = stage.name
                event.regions = regions
                event.tasks = tasks
                event.participants = participants
                event.isolation = isolation
                event.commit()
            }
        }
    }

    companion object {
        /**
         * Average region work above which dynamic claiming beats dataflow ordering: measured on 26.3, heavy
         * entity regions finished about 6% sooner when claimed, cheap random-tick regions about 2x sooner in
         * dataflow order.
         */
        private const val CLAIM_MIN_REGION_NANOS = 100_000.0

        /**
         * Default cost of involving one more thread in a wave, in nanoseconds (`vanadium.participantCostNanos`, 0 to
         * 1,000,000; 0 always uses every worker). See [participants] and the wake-latency cases of WorkerPoolBench.
         */
        private val PARTICIPANT_COST_NANOS =
            DeveloperProperties.integer("vanadium.participantCostNanos", 2_000, 0, 1_000_000).toDouble()

        private const val COST_SMOOTHING = 0.2

        /**
         * Default [flatParticipants] share (`vanadium.criticalPathShare`): the other threads finish within this share
         * of the longest task's expected time, leaving room for its late start and for estimates that run short.
         * Valid values are above 0 and at most 1 (beyond 1 the bound would knowingly lengthen the wave past its longest
         * task), or exactly 0, which turns the bound off: the measured "cap disabled" comparison.
         */
        private val CRITICAL_PATH_SHARE = DeveloperProperties.number(
            "vanadium.criticalPathShare", 0.8, "0 (no bound) or a number above 0 and at most 1",
        ) { it >= 0.0 && it <= 1.0 }

        /** JVM property for [spawnParticipants], read at server start ([DeveloperProperties.participantLimit]). */
        const val SPAWN_PARTICIPANTS_PROPERTY = "vanadium.spawnParticipants"
    }
}

/** A tick's waves, in order: those of a [RegionGrid] and the flat ones, whose tasks may all overlap. */
enum class Stage {
    SCHEDULED_TICK,
    SPAWNING,
    CHUNK,

    /** Flat. */
    ENTITY,
    BLOCK_ENTITY,

    /** Flat: what changed about every entity. */
    TRACKING,

    /** Flat: what each player gets to see of it. */
    OUTPUT,
}

/** Independent jobs run through [TickScheduler.prepare], named for profiles and JFR events. */
enum class PreparationKind {
    /** Natural spawn counts over entity slices. */
    SPAWN_COUNTS,

    /** Chunk section serialization for a player's chunk batch. */
    CHUNK_PACKETS,
}
