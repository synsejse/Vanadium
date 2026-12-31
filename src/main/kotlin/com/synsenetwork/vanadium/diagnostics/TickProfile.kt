package com.synsenetwork.vanadium.diagnostics

import com.google.gson.JsonObject
import com.synsenetwork.vanadium.tick.PreparationKind
import com.synsenetwork.vanadium.tick.Region
import com.synsenetwork.vanadium.tick.Stage
import java.util.EnumMap
import kotlin.math.ceil

/** Bounded samples aggregated on the server thread after each completion barrier. */
class TickProfile {
    private val ticks = Samples()
    private val stages = EnumMap<Stage, StageStats>(Stage::class.java).apply { Stage.entries.forEach { put(it, StageStats()) } }
    private val preparations = EnumMap<PreparationKind, PreparationStats>(PreparationKind::class.java)
    private val phases = LinkedHashMap<String, Samples>()

    fun recordTick(nanos: Long) = ticks.add(nanos)

    fun isFull(): Boolean = ticks.size == MAX_SAMPLES

    fun recordStage(stage: Stage, nanos: Long) = stages.getValue(stage).durations.add(nanos)

    /** One step of the frame (`Frame.run`): its waves and what the server thread does around them. */
    fun recordPhase(phase: String, nanos: Long) = phases.getOrPut(phase) { Samples() }.add(nanos)

    fun recordRegions(stage: Stage, durations: LongArray, count: Int = durations.size) {
        val stats = stages.getValue(stage)
        for (i in 0 until count) {
            stats.regionDurations.add(durations[i])
            stats.busyNanos += durations[i]
        }
    }

    /** What the threads of a flat wave spent on its tasks, together. */
    fun recordBusy(stage: Stage, nanos: Long) {
        stages.getValue(stage).busyNanos += nanos
    }

    /** Tasks that did not run for want of time and wait for the next tick (`carryOver`). */
    fun recordCarriedOver(stage: Stage, tasks: Long) {
        stages.getValue(stage).carriedOver += tasks
    }

    fun recordWait(stage: Stage, nanos: Long) {
        stages.getValue(stage).waitNanos += nanos
    }

    /** Wall time of one wave and the threads able to claim its regions; the denominator of utilization. */
    fun recordWaveCapacity(stage: Stage, nanos: Long, participants: Int) {
        val stats = stages.getValue(stage)
        stats.capacityNanos += nanos * participants
        stats.participantWaves++
        stats.participants += participants
    }

    fun recordPreparation(kind: PreparationKind, jobs: Int, nanos: Long) {
        val stats = preparations.getOrPut(kind) { PreparationStats() }
        stats.durations.add(nanos)
        stats.jobs += jobs
    }

    /** A wave with no regions: every task ran on its own. */
    fun recordFlatWave(stage: Stage, tasks: Int) {
        val stats = stages.getValue(stage)
        stats.waves++
        stats.tasks += tasks
    }

    /**
     * The groups a flat wave's tasks were claimed in: how many, the longest one's time and how long after the wave's
     * start it started, and how many had not finished when the dispatching thread ran out of groups to claim (it
     * waited for those). Report data only (`PersistentTickTasks.recordLastWave`); nothing reads it back.
     */
    fun recordFlatGroups(stage: Stage, groups: Int, longestNanos: Long, longestStartNanos: Long, runningAtTail: Int) =
        stages.getValue(stage).flatGroups.record(groups, longestNanos, longestStartNanos, runningAtTail)

    fun recordWave(stage: Stage, regions: List<Region>) {
        if (regions.isEmpty()) return
        val stats = stages.getValue(stage)
        stats.waves++
        stats.regions += regions.size
        for (region in regions) {
            stats.tasks += region.taskCount()
            stats.maxTasksPerRegion = maxOf(stats.maxTasksPerRegion, region.taskCount())
        }
    }

    /** Complete capture data. Times are milliseconds; shares are fractions. */
    fun toJson(): JsonObject = JsonObject().apply {
        add("ticks", ticks.toJson())
        add("split", JsonObject().apply {
            val tickNanos = ticks.totalNanos
            if (tickNanos == 0L) {
                addProperty("stageWaves", 0.0)
                addProperty("preparation", 0.0)
                addProperty("serial", 0.0)
            } else {
                val stageNanos = stages.values.sumOf { it.durations.totalNanos }
                val preparationNanos = preparations.values.sumOf { it.durations.totalNanos }
                val serialNanos = maxOf(0, tickNanos - stageNanos - preparationNanos)
                addProperty("stageWaves", stageNanos.toDouble() / tickNanos)
                addProperty("preparation", preparationNanos.toDouble() / tickNanos)
                addProperty("serial", serialNanos.toDouble() / tickNanos)
            }
        })
        add("stages", JsonObject().apply { for ((stage, stats) in stages) add(stage.name, stats.toJson()) })
        add("preparations", JsonObject().apply {
            for ((kind, stats) in preparations) add(kind.name, JsonObject().apply {
                add("duration", stats.durations.toJson())
                addProperty("jobs", stats.jobs)
            })
        })
        add("phases", JsonObject().apply { phases.forEach { (phase, samples) -> add(phase, samples.toJson()) } })
    }

    private class StageStats {
        val durations = Samples()
        val regionDurations = Samples()
        var waitNanos = 0L
        var busyNanos = 0L
        var capacityNanos = 0L
        var waves = 0L
        var regions = 0L
        var tasks = 0L
        var carriedOver = 0L
        var maxTasksPerRegion = 0
        val flatGroups = FlatGroupStats()
        var participantWaves = 0L
        var participants = 0L

        fun toJson(): JsonObject = JsonObject().apply {
            add("execution", durations.toJson())
            add("regionExecution", regionDurations.toJson())
            addProperty("callerTailWaitMs", waitNanos / 1e6)
            addProperty("waves", waves)
            addProperty("regions", regions)
            addProperty("tasks", tasks)
            addProperty("carriedOver", carriedOver)
            addProperty("maxTasksPerRegion", maxTasksPerRegion)
            if (capacityNanos > 0) addProperty("utilization", minOf(1.0, busyNanos.toDouble() / capacityNanos))
            if (participantWaves > 0) addProperty("avgParticipants", participants.toDouble() / participantWaves)
            flatGroups.addTo(this)
        }
    }

    /** [recordFlatGroups] per stage; only flat waves with groups (entities) have any. */
    private class FlatGroupStats {
        var groups = 0L
        val longestGroups = Samples()
        val longestGroupStarts = Samples()
        var groupsRunningAtTail = 0L

        fun record(groups: Int, longestNanos: Long, longestStartNanos: Long, runningAtTail: Int) {
            this.groups += groups
            longestGroups.add(longestNanos)
            longestGroupStarts.add(longestStartNanos)
            groupsRunningAtTail += runningAtTail
        }

        fun addTo(stage: JsonObject) {
            if (longestGroups.count == 0L) return
            stage.addProperty("groups", groups)
            // Per wave: the longest group, and the groups other threads were still running when the caller's tail wait began.
            stage.add("longestGroup", longestGroups.toJson())
            stage.add("longestGroupStart", longestGroupStarts.toJson())
            stage.addProperty("groupsRunningAtTailStart", groupsRunningAtTail.toDouble() / longestGroups.count)
        }
    }

    private class PreparationStats {
        val durations = Samples()
        var jobs = 0L
    }

    /** Stores the first [MAX_SAMPLES] durations; totals continue so truncation is explicit. */
    internal class Samples {
        private var values = LongArray(256)
        var size = 0
            private set
        var count = 0L
            private set
        var totalNanos = 0L
            private set

        fun add(nanos: Long) {
            count++
            totalNanos += nanos
            if (size == MAX_SAMPLES) return
            if (size == values.size) values = values.copyOf(minOf(MAX_SAMPLES, size * 2))
            values[size++] = nanos
        }

        fun toJson(): JsonObject {
            val json = JsonObject()
            json.addProperty("count", count)
            json.addProperty("totalMs", totalNanos / 1e6)
            if (size == 0) return json
            val sorted = values.copyOf(size)
            sorted.sort()
            json.addProperty("avgMs", totalNanos / (count * 1e6))
            json.addProperty("p50Ms", percentile(sorted, 50) / 1e6)
            json.addProperty("p95Ms", percentile(sorted, 95) / 1e6)
            json.addProperty("p99Ms", percentile(sorted, 99) / 1e6)
            json.addProperty("percentileSamples", size)
            return json
        }

        companion object {
            fun percentile(sorted: LongArray, percent: Int): Long = sorted[ceil(sorted.size * percent / 100.0).toInt() - 1]
        }
    }

    companion object {
        const val MAX_SAMPLES = 65_536
    }
}
