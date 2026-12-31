package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.tick.Stage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What a capture measured of its ticks: a bounded number of samples and their totals, added up on the server thread
 * after each wave. {@link TickProfiler} starts and ends a capture. All times come in nanoseconds.
 */
public final class TickProfile {
    /** Durations kept of one kind; a capture ends when it has as many ticks. */
    static final int MAX_SAMPLES = 65_536;

    /** Stages that the summary names, the slowest first. */
    private static final int SUMMARY_STAGES = 3;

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

            long[] sorted = this.sorted();
            json.addProperty("avgMs", this.totalNanos / (this.count * 1e6));
            json.addProperty("p50Ms", percentile(sorted, 50) / 1e6);
            json.addProperty("p95Ms", percentile(sorted, 95) / 1e6);
            json.addProperty("p99Ms", percentile(sorted, 99) / 1e6);
            json.addProperty("percentileSamples", this.size);
            return json;
        }

        private long[] sorted() {
            long[] sorted = Arrays.copyOf(this.values, this.size);
            Arrays.sort(sorted);
            return sorted;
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

        /** The longest group of each wave whose tasks were claimed in {@link #groups}; only entities have any. */
        private final Samples longestGroups = new Samples();

        /** How long the server thread waited at the end of its waves for the other threads. */
        private long waitNanos;

        /** What all threads spent on tasks, and what they could have spent on them while the waves ran. */
        private long busyNanos;
        private long capacityNanos;

        private long waves;
        private long regions;
        private long tasks;
        private long carriedOver;
        private long groups;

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
            if (this.capacityNanos > 0) {
                json.addProperty("utilization", Math.min(1.0, (double) this.busyNanos / this.capacityNanos));
            }
            if (this.participantWaves > 0) {
                json.addProperty("avgParticipants", (double) this.participants / this.participantWaves);
            }
            if (this.groups > 0) {
                json.addProperty("groups", this.groups);
                json.add("longestGroup", this.longestGroups.toJson());
            }
            return json;
        }
    }

    private final Samples ticks = new Samples();

    /** Every stage has an entry. */
    private final Map<Stage, StageStats> stages = new EnumMap<>(Stage.class);

    /** In the order of the frame. */
    private final Map<String, Samples> phases = new LinkedHashMap<>();

    public TickProfile() {
        for (Stage stage : Stage.values()) {
            this.stages.put(stage, new StageStats());
        }
    }

    void recordTick(long nanos) {
        this.ticks.add(nanos);
    }

    boolean isFull() {
        return this.ticks.size == MAX_SAMPLES;
    }

    /** One step of the frame ({@code TickFrame.run}): its waves and what the server thread does around them. */
    public void recordPhase(String phase, long nanos) {
        this.phases.computeIfAbsent(phase, _ -> new Samples()).add(nanos);
    }

    /** One run of a stage, with or without a wave. */
    public void recordStage(Stage stage, long nanos) {
        this.stages.get(stage).durations.add(nanos);
    }

    /** One wave; a flat one has no {@code regions} (0). */
    public void recordWave(Stage stage, int regions, int tasks) {
        StageStats stats = this.stages.get(stage);
        stats.waves++;
        stats.regions += regions;
        stats.tasks += tasks;
    }

    /** The first {@code count} of {@code durations} are how long a wave's regions took. */
    public void recordRegions(Stage stage, long[] durations, int count) {
        StageStats stats = this.stages.get(stage);
        for (int i = 0; i < count; i++) {
            stats.regionDurations.add(durations[i]);
            stats.busyNanos += durations[i];
        }
    }

    /** The groups that a flat wave's tasks were claimed in, and the longest one's time: no wave ends before it. */
    public void recordGroups(Stage stage, int groups, long longestNanos) {
        StageStats stats = this.stages.get(stage);
        stats.groups += groups;
        stats.longestGroups.add(longestNanos);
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

    /** The headline numbers of a capture that took {@code seconds}; {@link #toJson} has the rest. */
    String summary(double seconds) {
        if (this.ticks.count == 0) {
            return String.format(Locale.ROOT, "no ticks captured in %.1fs", seconds);
        }

        double nanosToMillisPerTick = 1 / (this.ticks.count * 1e6);
        StringBuilder summary = new StringBuilder(String.format(Locale.ROOT,
                "%d ticks in %.1fs · tick avg %.2f ms, p95 %.2f ms", this.ticks.count, seconds,
                this.ticks.totalNanos * nanosToMillisPerTick, Samples.percentile(this.ticks.sorted(), 95) / 1e6));

        // A stage's time covers all levels: it is per server tick, not per level's run of the stage.
        List<Stage> slowest = new ArrayList<>(this.stages.keySet());
        slowest.removeIf(stage -> this.stages.get(stage).tasks == 0);
        slowest.sort(Comparator.comparingLong((Stage stage) -> -this.stages.get(stage).durations.totalNanos));
        for (int i = 0; i < Math.min(SUMMARY_STAGES, slowest.size()); i++) {
            Stage stage = slowest.get(i);
            summary.append(i == 0 ? "\nSlowest stages, ms per tick: " : " · ").append(String.format(Locale.ROOT,
                    "%s %.2f", stage, this.stages.get(stage).durations.totalNanos * nanosToMillisPerTick));
        }
        return summary.toString();
    }

    /** Complete capture data. Times are milliseconds; shares are fractions. */
    public JsonObject toJson() {
        JsonObject stages = new JsonObject();
        this.stages.forEach((stage, stats) -> stages.add(stage.name(), stats.toJson()));

        JsonObject phases = new JsonObject();
        this.phases.forEach((phase, samples) -> phases.add(phase, samples.toJson()));

        JsonObject json = new JsonObject();
        json.add("ticks", this.ticks.toJson());
        json.add("split", this.splitToJson());
        json.add("stages", stages);
        json.add("phases", phases);
        return json;
    }

    /** How the ticks' time divides into waves and the rest, which only the server thread ran. */
    private JsonObject splitToJson() {
        long stageNanos = 0;
        for (StageStats stats : this.stages.values()) {
            stageNanos += stats.durations.totalNanos;
        }

        // The console can end a capture in the middle of a tick, whose waves are in it by then, but not its time.
        long serialNanos = Math.max(0, this.ticks.totalNanos - stageNanos);

        JsonObject split = new JsonObject();
        split.addProperty("stageWaves", this.shareOfTicks(stageNanos));
        split.addProperty("serial", this.shareOfTicks(serialNanos));
        return split;
    }

    private double shareOfTicks(long nanos) {
        return this.ticks.totalNanos == 0 ? 0.0 : (double) nanos / this.ticks.totalNanos;
    }
}
