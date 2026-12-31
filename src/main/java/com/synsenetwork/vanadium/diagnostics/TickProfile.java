package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.tick.PreparationKind;
import com.synsenetwork.vanadium.tick.Region;
import com.synsenetwork.vanadium.tick.Stage;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a capture measured of its ticks: a bounded number of samples and their totals, added up on the server thread
 * after each wave. {@link TickProfiler} starts and ends a capture. All times come in nanoseconds.
 */
public final class TickProfile {
    /** Durations kept of one kind; a capture ends when it has as many ticks. */
    static final int MAX_SAMPLES = 65_536;

    /** Durations of one kind: the first {@link #MAX_SAMPLES}, and the totals of all, so that a cut shows. */
    static final class Samples {
        private static final int INITIAL_CAPACITY = 256;

        private long[] values = new long[INITIAL_CAPACITY];
        private int size;
        private long count;
        private long totalNanos;

        private void add(long nanos) {
            this.count++;
            this.totalNanos += nanos;
            if (this.size == MAX_SAMPLES) {
                return;
            }

            if (this.size == this.values.length) {
                this.values = Arrays.copyOf(this.values, Math.min(MAX_SAMPLES, this.size * 2));
            }
            this.values[this.size++] = nanos;
        }

        private JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("count", this.count);
            json.addProperty("totalMs", this.totalNanos / 1e6);
            if (this.size == 0) {
                return json;
            }

            long[] sorted = Arrays.copyOf(this.values, this.size);
            Arrays.sort(sorted);
            json.addProperty("avgMs", this.totalNanos / (this.count * 1e6));
            json.addProperty("p50Ms", percentile(sorted, 50) / 1e6);
            json.addProperty("p95Ms", percentile(sorted, 95) / 1e6);
            json.addProperty("p99Ms", percentile(sorted, 99) / 1e6);
            json.addProperty("percentileSamples", this.size);
            return json;
        }

        /** By nearest rank. */
        static long percentile(long[] sorted, int percent) {
            return sorted[(int) Math.ceil(sorted.length * percent / 100.0) - 1];
        }
    }

    /** What one stage's waves took together. */
    private static final class StageStats {
        private final Samples durations = new Samples();
        private final Samples regionDurations = new Samples();
        private final FlatGroupStats flatGroups = new FlatGroupStats();

        /** How long the server thread waited at the end of its waves for the other threads. */
        private long waitNanos;

        /** What all threads spent on tasks, and what they could have spent on them while the waves ran. */
        private long busyNanos;
        private long capacityNanos;

        private long waves;
        private long regions;
        private long tasks;
        private long carriedOver;
        private int maxTasksPerRegion;

        /** The waves whose threads were counted, and those threads together. */
        private long participantWaves;
        private long participants;

        private JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.add("execution", this.durations.toJson());
            json.add("regionExecution", this.regionDurations.toJson());
            json.addProperty("callerTailWaitMs", this.waitNanos / 1e6);
            json.addProperty("waves", this.waves);
            json.addProperty("regions", this.regions);
            json.addProperty("tasks", this.tasks);
            json.addProperty("carriedOver", this.carriedOver);
            json.addProperty("maxTasksPerRegion", this.maxTasksPerRegion);
            if (this.capacityNanos > 0) {
                json.addProperty("utilization", Math.min(1.0, (double) this.busyNanos / this.capacityNanos));
            }
            if (this.participantWaves > 0) {
                json.addProperty("avgParticipants", (double) this.participants / this.participantWaves);
            }
            this.flatGroups.addTo(json);
            return json;
        }
    }

    /** {@link #recordFlatGroups} per stage; only flat waves with groups (entities) have any. */
    private static final class FlatGroupStats {
        /** One sample per wave. */
        private final Samples longestGroups = new Samples();
        private final Samples longestGroupStarts = new Samples();

        private long groups;

        /** Those that other threads still ran when the caller's tail wait began. */
        private long groupsRunningAtTail;

        private void addTo(JsonObject stage) {
            if (this.longestGroups.count == 0) {
                return;
            }

            stage.addProperty("groups", this.groups);
            stage.add("longestGroup", this.longestGroups.toJson());
            stage.add("longestGroupStart", this.longestGroupStarts.toJson());
            stage.addProperty("groupsRunningAtTailStart",
                    (double) this.groupsRunningAtTail / this.longestGroups.count);
        }
    }

    /** What one kind of preparation took. */
    private static final class PreparationStats {
        private final Samples durations = new Samples();
        private long jobs;
    }

    private final Samples ticks = new Samples();

    /** Every stage has an entry. */
    private final Map<Stage, StageStats> stages = new EnumMap<>(Stage.class);
    private final Map<PreparationKind, PreparationStats> preparations = new EnumMap<>(PreparationKind.class);

    /** In the order of the frame. */
    private final Map<String, Samples> phases = new LinkedHashMap<>();

    public TickProfile() {
        for (Stage stage : Stage.values()) {
            this.stages.put(stage, new StageStats());
        }
    }

    public void recordTick(long nanos) {
        this.ticks.add(nanos);
    }

    boolean isFull() {
        return this.ticks.size == MAX_SAMPLES;
    }

    /** One step of the frame ({@code Frame.run}): its waves and what the server thread does around them. */
    public void recordPhase(String phase, long nanos) {
        this.phases.computeIfAbsent(phase, _ -> new Samples()).add(nanos);
    }

    public void recordPreparation(PreparationKind kind, int jobs, long nanos) {
        PreparationStats stats = this.preparations.computeIfAbsent(kind, _ -> new PreparationStats());
        stats.durations.add(nanos);
        stats.jobs += jobs;
    }

    /** One run of a stage, with or without a wave. */
    public void recordStage(Stage stage, long nanos) {
        this.stages.get(stage).durations.add(nanos);
    }

    public void recordWave(Stage stage, List<Region> regions) {
        if (regions.isEmpty()) {
            return;
        }

        StageStats stats = this.stages.get(stage);
        stats.waves++;
        stats.regions += regions.size();
        for (Region region : regions) {
            stats.tasks += region.taskCount();
            stats.maxTasksPerRegion = Math.max(stats.maxTasksPerRegion, region.taskCount());
        }
    }

    /** The first {@code count} of {@code durations} are how long a wave's regions took. */
    public void recordRegions(Stage stage, long[] durations, int count) {
        StageStats stats = this.stages.get(stage);
        for (int i = 0; i < count; i++) {
            stats.regionDurations.add(durations[i]);
            stats.busyNanos += durations[i];
        }
    }

    /** A wave with no regions: every task ran on its own. */
    public void recordFlatWave(Stage stage, int tasks) {
        StageStats stats = this.stages.get(stage);
        stats.waves++;
        stats.tasks += tasks;
    }

    /**
     * The groups a flat wave's tasks were claimed in: how many, the longest one's time and how long after the wave's
     * start it started, and how many had not finished when the dispatching thread ran out of groups to claim (it
     * waited for those). Report data only ({@code PersistentTickTasks.recordLastWave}); nothing reads it back.
     */
    public void recordFlatGroups(Stage stage, int groups, long longestNanos, long longestStartNanos,
                                 int runningAtTail) {
        FlatGroupStats stats = this.stages.get(stage).flatGroups;
        stats.groups += groups;
        stats.longestGroups.add(longestNanos);
        stats.longestGroupStarts.add(longestStartNanos);
        stats.groupsRunningAtTail += runningAtTail;
    }

    /** What the threads of a flat wave spent on its tasks, together. */
    public void recordBusy(Stage stage, long nanos) {
        this.stages.get(stage).busyNanos += nanos;
    }

    /** How long the server thread waited at a wave's end for the other threads. */
    public void recordWait(Stage stage, long nanos) {
        this.stages.get(stage).waitNanos += nanos;
    }

    /** Wall time of one wave and the threads able to claim its regions; the denominator of utilization. */
    public void recordWaveCapacity(Stage stage, long nanos, int participants) {
        StageStats stats = this.stages.get(stage);
        stats.capacityNanos += nanos * participants;
        stats.participantWaves++;
        stats.participants += participants;
    }

    /** Tasks that did not run for want of time and wait for the next tick ({@code carryOver}). */
    public void recordCarriedOver(Stage stage, long tasks) {
        this.stages.get(stage).carriedOver += tasks;
    }

    /** Complete capture data. Times are milliseconds; shares are fractions. */
    public JsonObject toJson() {
        JsonObject stages = new JsonObject();
        this.stages.forEach((stage, stats) -> stages.add(stage.name(), stats.toJson()));

        JsonObject preparations = new JsonObject();
        this.preparations.forEach((kind, stats) -> {
            JsonObject preparation = new JsonObject();
            preparation.add("duration", stats.durations.toJson());
            preparation.addProperty("jobs", stats.jobs);
            preparations.add(kind.name(), preparation);
        });

        JsonObject phases = new JsonObject();
        this.phases.forEach((phase, samples) -> phases.add(phase, samples.toJson()));

        JsonObject json = new JsonObject();
        json.add("ticks", this.ticks.toJson());
        json.add("split", this.splitToJson());
        json.add("stages", stages);
        json.add("preparations", preparations);
        json.add("phases", phases);
        return json;
    }

    /** How the ticks' time divides into waves, preparations and the rest, which only the server thread ran. */
    private JsonObject splitToJson() {
        long stageNanos = 0;
        for (StageStats stats : this.stages.values()) {
            stageNanos += stats.durations.totalNanos;
        }
        long preparationNanos = 0;
        for (PreparationStats stats : this.preparations.values()) {
            preparationNanos += stats.durations.totalNanos;
        }
        // What is measured can overlap.
        long serialNanos = Math.max(0, this.ticks.totalNanos - stageNanos - preparationNanos);

        JsonObject split = new JsonObject();
        split.addProperty("stageWaves", this.shareOfTicks(stageNanos));
        split.addProperty("preparation", this.shareOfTicks(preparationNanos));
        split.addProperty("serial", this.shareOfTicks(serialNanos));
        return split;
    }

    private double shareOfTicks(long nanos) {
        return this.ticks.totalNanos == 0 ? 0.0 : (double) nanos / this.ticks.totalNanos;
    }
}
