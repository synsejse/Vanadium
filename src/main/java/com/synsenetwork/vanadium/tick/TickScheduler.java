package com.synsenetwork.vanadium.tick;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.config.DeveloperProperties;
import com.synsenetwork.vanadium.diagnostics.PreparationEvent;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.diagnostics.WaveEvent;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.LongConsumer;

/**
 * Runs a tick's stages, each as one wave of the worker pool that ends before the next begins. Tasks of a flat stage may
 * all overlap ({@link #runFlat}). Every other stage's tasks are planned into regions that adapt to where the work is
 * ({@link RegionGrid}); regions within {@link #isolation} chunks of each other never run at the same time. Server
 * thread only.
 *
 * <p>Each wave involves only as many threads as its estimated work pays for ({@link #participants}); estimates come
 * from the grids for region stages and from measured busy time per task for flat and preparation waves. A flat wave
 * whose longest task is known also gets no more threads than finish the rest of its work while that task runs
 * ({@link #flatParticipants}).
 *
 * <p>Natural spawning waves ({@link Stage#SPAWNING}) may also be bounded by an experimental {@link #spawnParticipants}
 * ceiling ({@code -Dvanadium.spawnParticipants}, default {@code auto}: no bound). The bound lowers the participants the
 * wave is offered and records, never raises them, and does not guarantee that many threads find work; the learned
 * estimates, region plan, spawn-count preparation and every other stage are unchanged.
 */
public final class TickScheduler {
    /**
     * JVM property for {@link #spawnParticipants}, read at server start ({@link DeveloperProperties#participantLimit}).
     */
    public static final String SPAWN_PARTICIPANTS_PROPERTY = "vanadium.spawnParticipants";

    /**
     * Average region work above which dynamic claiming beats dataflow ordering: measured on 26.3, heavy entity regions
     * finished about 6% sooner when claimed, cheap random-tick regions about 2x sooner in dataflow order.
     */
    private static final double CLAIM_MIN_REGION_NANOS = 100_000;

    /**
     * Default cost of involving one more thread in a wave, in nanoseconds ({@code vanadium.participantCostNanos}, 0 to
     * 1,000,000; 0 always uses every worker). See {@link #participants} and the wake-latency cases of WorkerPoolBench.
     */
    private static final double PARTICIPANT_COST_NANOS =
            DeveloperProperties.integer("vanadium.participantCostNanos", 2_000, 0, 1_000_000);

    /**
     * Default {@link #flatParticipants} share ({@code vanadium.criticalPathShare}): the other threads finish within
     * this share of the longest task's expected time, leaving room for its late start and for estimates that run short.
     * Valid values are above 0 and at most 1 (beyond 1 the bound would knowingly lengthen the wave past its longest
     * task), or exactly 0, which turns the bound off: the measured "cap disabled" comparison.
     */
    private static final double CRITICAL_PATH_SHARE = DeveloperProperties.number("vanadium.criticalPathShare", 0.8,
            "0 (no bound) or a number above 0 and at most 1", value -> value >= 0 && value <= 1);

    private static final double COST_SMOOTHING = 0.2;

    /**
     * One wave of a stage while it runs, with the bookkeeping around it: the watchdog's watch, the caller's tail wait
     * and the wave's capacity for the profile, and its JFR event.
     */
    private final class MeasuredWave implements AutoCloseable {
        private final Stage stage;
        private final int participants;
        private final @Nullable TickProfile recording = TickScheduler.this.profile;
        private final WaveEvent event = new WaveEvent();
        private final long start;

        /** Null unless wave diagnostics are on. */
        private final WaveDiagnostics.@Nullable Watch watch;

        /** A flat wave has no {@code regions} and no {@code isolation} (0). */
        private MeasuredWave(Stage stage, int tasks, int regions, int participants, int isolation) {
            this.stage = stage;
            this.participants = participants;
            this.event.stage = stage.name();
            this.event.tasks = tasks;
            this.event.regions = regions;
            this.event.participants = participants;
            this.event.isolation = isolation;
            this.event.begin();
            this.start = System.nanoTime();
            WaveDiagnostics diagnostics = TickScheduler.this.diagnostics;
            this.watch = diagnostics != null ? diagnostics.watch(stage, isolation) : null;
        }

        /** What to run instead of {@code tasks}, so that the watchdog sees them. */
        private List<? extends Runnable> watched(List<? extends Runnable> tasks) {
            return this.watch != null ? this.watch.wrap(tasks) : tasks;
        }

        /** Hears the caller's tail wait; null without a profile. */
        private @Nullable LongConsumer waitRecorder() {
            TickProfile recording = this.recording;
            return recording != null ? nanos -> recording.recordWait(this.stage, nanos) : null;
        }

        @Override
        public void close() {
            if (this.watch != null) {
                this.watch.close();
            }
            if (this.recording != null) {
                this.recording.recordWaveCapacity(this.stage, System.nanoTime() - this.start, this.participants);
            }
            this.event.commit();
        }
    }

    private final WorkerPool pool;
    private final Interactions interactions;

    /** What involving one more thread costs a wave; 0 always uses every worker. */
    private final double participantCostNanos;

    /**
     * Share of a flat wave's longest task within which the other threads should finish ({@link #flatParticipants}); 0
     * never bounds.
     */
    private final double criticalPathShare;

    /**
     * Most participants of a spawning wave, the caller included, on top of {@link #participants}; null adds no bound.
     * Experimental: 1 runs the spawning regions inline on the caller, in plan order.
     */
    private final @Nullable Integer spawnParticipants;

    /** Smoothed busy time per task of flat waves by stage, and per job of preparations by kind; 0 before any. */
    private final double[] flatNanosPerTask = new double[Stage.values().length];
    private final double[] preparationNanosPerJob = new double[PreparationKind.values().length];

    private int isolation;
    private @Nullable TickProfile profile;
    private @Nullable WaveDiagnostics diagnostics;

    /**
     * The stage last begun, or null before the first. A plain write: the watchdog thread may read a stale value, which
     * costs nothing until it fires.
     */
    private @Nullable Stage currentStage;

    public TickScheduler(WorkerPool pool, Interactions interactions, int isolation,
                         @Nullable Integer spawnParticipants) {
        this(pool, interactions, isolation, PARTICIPANT_COST_NANOS, CRITICAL_PATH_SHARE, spawnParticipants);
    }

    TickScheduler(WorkerPool pool, Interactions interactions, int isolation, double participantCostNanos,
                  double criticalPathShare, @Nullable Integer spawnParticipants) {
        if (spawnParticipants != null && spawnParticipants < 1) {
            throw new IllegalArgumentException(
                    "a spawning wave has at least 1 participant (the caller), not " + spawnParticipants);
        }

        this.pool = pool;
        this.interactions = interactions;
        this.participantCostNanos = participantCostNanos;
        this.criticalPathShare = criticalPathShare;
        this.spawnParticipants = spawnParticipants;
        this.setIsolation(isolation);
    }

    /** For checks that want every worker in a wave, however little work it has. */
    public static TickScheduler usingEveryWorker(WorkerPool pool, Interactions interactions, int isolation) {
        return new TickScheduler(pool, interactions, isolation, 0, CRITICAL_PATH_SHARE, null);
    }

    public int workerCount() {
        return this.pool.workerCount();
    }

    /** Chunks between work that may run at the same time, 1 to {@link RegionGrid#MAX_ISOLATION}. */
    public int isolation() {
        return this.isolation;
    }

    /** Applies from the next wave. */
    public void setIsolation(int isolation) {
        this.isolation = Math.clamp(isolation, 1, RegionGrid.MAX_ISOLATION);
    }

    public @Nullable TickProfile profile() {
        return this.profile;
    }

    /** What records the following waves, or null. */
    public void setProfile(@Nullable TickProfile profile) {
        this.profile = profile;
    }

    public @Nullable WaveDiagnostics diagnostics() {
        return this.diagnostics;
    }

    public void setDiagnostics(@Nullable WaveDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    public boolean hasDetailedDiagnostics() {
        return this.diagnostics != null && this.diagnostics.isDetailed();
    }

    /** For the watchdog crash report. */
    public @Nullable Stage currentStage() {
        return this.currentStage;
    }

    /** {@link WorkerPool#latestWaveProgress}, for the watchdog crash report. */
    public String latestWaveProgress() {
        return this.pool.latestWaveProgress();
    }

    public @Nullable Integer spawnParticipants() {
        return this.spawnParticipants;
    }

    /** {@link #spawnParticipants} as results and benchmark arms record it: the limit, or {@code auto}. */
    public String spawnParticipantsLabel() {
        return this.spawnParticipants != null ? this.spawnParticipants.toString() : "auto";
    }

    /**
     * Threads worth involving in a wave of {@code tasks} tasks and about {@code estimatedNanos} of work, the caller
     * included. With W of work over p participants, each costing c to involve (its share of the wake-up fan-out, claim
     * and barrier traffic, cold caches), the wave takes about W / p + c * p, least at p = sqrt(W / c): each
     * participant's slice is then sqrt(W * c), so larger waves get both more threads and larger slices. Waves too small
     * to pay for a second thread run inline on the caller. Unknown cost (0) uses every worker. The pool gives the slots
     * to its lowest-numbered workers.
     */
    int participants(int tasks, double estimatedNanos) {
        int most = Math.max(1, Math.min(this.pool.workerCount() + 1, tasks));
        if (estimatedNanos <= 0 || this.participantCostNanos <= 0) {
            return most;
        }
        return Math.clamp((int) Math.sqrt(estimatedNanos / this.participantCostNanos), 1, most);
    }

    /**
     * Threads, the caller included, for a flat wave of {@code units} work items whose longest task is expected to take
     * {@code longestNanos} (0 when unknown): {@link #participants}, and no more than finish the rest of the wave's work
     * within {@link #criticalPathShare} of that task's time. The wave cannot end before its longest task does; threads
     * beyond those would only add claim traffic and spin through the tail, the time the caller waits for that task.
     */
    public int flatParticipants(Stage stage, int units, double longestNanos) {
        return this.flatParticipants(units, this.flatNanosPerTask[stage.ordinal()] * units, longestNanos);
    }

    /** {@link #flatParticipants(Stage, int, double)} for a wave of about {@code estimatedNanos} of work. */
    int flatParticipants(int units, double estimatedNanos, double longestNanos) {
        int threads = this.participants(units, estimatedNanos);
        if (longestNanos <= 0 || estimatedNanos <= 0 || this.criticalPathShare <= 0) {
            return threads;
        }

        // One thread runs the longest task; the others share the rest.
        double restNanos = Math.max(0, estimatedNanos - longestNanos);
        int others = (int) Math.ceil(restNanos / (longestNanos * this.criticalPathShare));
        return Math.min(threads, Math.max(1, 1 + others));
    }

    /** Feeds a wave's busy time into a per-task estimate. */
    private static void learn(double[] estimates, int slot, long busyNanos, int tasks) {
        if (busyNanos <= 0 || tasks == 0) {
            return;
        }

        double sample = (double) busyNanos / tasks;
        double previous = estimates[slot];
        estimates[slot] = previous == 0 ? sample : previous + (sample - previous) * COST_SMOOTHING;
    }

    /** Independent preparation jobs only: inputs stay stable and jobs must not enqueue into stage grids. */
    public void prepare(PreparationKind kind, List<Runnable> jobs) {
        PreparationEvent event = new PreparationEvent();
        event.begin();
        long start = System.nanoTime();
        int participants = this.participants(
                jobs.size(), this.preparationNanosPerJob[kind.ordinal()] * jobs.size());
        try {
            long busyNanos = this.pool.runWave(jobs, null, participants, null);
            learn(this.preparationNanosPerJob, kind.ordinal(), busyNanos, jobs.size());
        } finally {
            if (this.profile != null) {
                this.profile.recordPreparation(kind, jobs.size(), System.nanoTime() - start);
            }
            event.kind = kind.name();
            event.jobs = jobs.size();
            event.participants = participants;
            event.commit();
        }
    }

    /** Starts a region stage's tick: ages {@code grid}'s idle chunks and drops what a failed wave left in it. */
    public void begin(RegionGrid grid) {
        this.currentStage = grid.stage();
        grid.beginTick();
    }

    /** Runs the work queued in {@code grid} as one wave, then clears it. */
    public void run(RegionGrid grid) {
        TickProfile recording = this.profile;
        long start = System.nanoTime();
        try {
            if (!grid.isEmpty()) {
                this.runWave(grid, recording);
            }
        } finally {
            if (recording != null) {
                recording.recordStage(grid.stage(), System.nanoTime() - start);
            }
            grid.endTick();
        }
    }

    /**
     * {@link #runFlat(Stage, List, int, int, WaveHomes)} of tasks that are a unit each, on as many threads as they pay
     * for.
     */
    public void runFlat(Stage stage, List<? extends Runnable> tasks) {
        int participants = this.participants(tasks.size(), this.flatNanosPerTask[stage.ordinal()] * tasks.size());
        this.runFlat(stage, tasks, tasks.size(), participants, null);
    }

    /**
     * Runs {@code tasks} as one wave with no regions or isolation: every task may run beside any other, so each must
     * protect what it shares ({@link Interactions} for entities).
     *
     * @param units the work items the tasks run between them (entities, when each task runs a group of them); costs are
     *              learned and reported per unit
     * @param participants what the estimates pay for, at most ({@link #flatParticipants})
     * @param homes says which participant runs which tasks, or null
     */
    public void runFlat(Stage stage, List<? extends Runnable> tasks, int units, int participants,
                        @Nullable WaveHomes homes) {
        if (tasks.isEmpty()) {
            return;
        }

        this.currentStage = stage;
        TickProfile recording = this.profile;
        if (recording != null) {
            recording.recordFlatWave(stage, units);
        }

        long start = System.nanoTime();
        try (MeasuredWave wave = new MeasuredWave(stage, units, 0, participants, 0)) {
            List<? extends Runnable> watched = wave.watched(tasks);
            LongConsumer waitRecorder = wave.waitRecorder();
            long busyNanos;
            if (stage == Stage.ENTITY) {
                // Singly: after the deadline exactly the last groups are left to wait (PersistentTickTasks).
                busyNanos = this.interactions.runWave(
                        () -> this.pool.runWaveSingly(watched, waitRecorder, participants, homes));
            } else {
                busyNanos = this.pool.runWave(watched, waitRecorder, participants, homes);
            }

            learn(this.flatNanosPerTask, stage.ordinal(), busyNanos, units);
            if (recording != null) {
                recording.recordBusy(stage, busyNanos);
            }
        } finally {
            if (recording != null) {
                recording.recordStage(stage, System.nanoTime() - start);
            }
        }
    }

    private void runWave(RegionGrid grid, @Nullable TickProfile recording) {
        Stage stage = grid.stage();
        List<Region> regions = grid.plan(this.pool.workerCount() + 1, this.isolation);
        if (recording != null) {
            recording.recordWave(stage, regions);
        }
        int participants = this.participants(
                Math.min(regions.size(), Math.max(1, grid.maxConcurrency())), grid.estimatedNanos());
        if (stage == Stage.SPAWNING && this.spawnParticipants != null) {
            participants = Math.min(participants, this.spawnParticipants);
        }

        try (MeasuredWave wave =
                     new MeasuredWave(stage, grid.taskCount(), regions.size(), participants, this.isolation)) {
            List<? extends Runnable> watched = wave.watched(regions);
            long[] durations = grid.durationBuffer(regions.size());
            long start = System.nanoTime();
            long busyNanos = -1;
            try {
                if (participants == 1) {
                    runInline(watched, durations);
                    return;
                }

                RegionWave regionWave = regionWave(grid, watched, durations);
                this.pool.runWave(regionWave.participants(participants), wave.waitRecorder(), participants, null);
                busyNanos = regionWave.busyNanos();
                if (regionWave.failure() != null) {
                    throw new RuntimeException("Vanadium worker task failed", regionWave.failure());
                }
            } finally {
                grid.recordWave(busyNanos >= 0 ? busyNanos : System.nanoTime() - start, durations);
                if (recording != null) {
                    recording.recordRegions(stage, durations, regions.size());
                }
            }
        }
    }

    /** Heavy regions pack best by dynamic claiming; cheap ones by dataflow, which never scans. */
    private static RegionWave regionWave(RegionGrid grid, List<? extends Runnable> regions, long[] durations) {
        if (grid.nanosPerRegion() >= CLAIM_MIN_REGION_NANOS) {
            return new ClaimWave(regions, grid.neighborStart(), grid.neighbors(), durations);
        }

        DataflowWave wave = grid.dataflow();
        wave.reset(regions, durations);
        return wave;
    }

    /** Runs the regions in plan order on the calling thread. A lone one's failure is thrown as it is. */
    private static void runInline(List<? extends Runnable> regions, long[] durations) {
        if (regions.size() == 1) {
            long start = System.nanoTime();
            try {
                regions.getFirst().run();
            } finally {
                durations[0] = System.nanoTime() - start;
            }
            return;
        }

        Throwable failure = null;
        for (int i = 0; i < regions.size(); i++) {
            long start = System.nanoTime();
            try {
                regions.get(i).run();
            } catch (Throwable t) {
                if (failure == null) {
                    failure = t;
                }
            }
            durations[i] = System.nanoTime() - start;
        }
        if (failure != null) {
            throw new RuntimeException("Vanadium worker task failed", failure);
        }
    }
}
