package com.synsenetwork.vanadium.diagnostics;

import com.synsenetwork.vanadium.tick.Region;
import com.synsenetwork.vanadium.tick.Stage;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Opt-in watchdog ({@code slowWaveMillis}): reports a wave that takes too long, with what its threads do. It reads
 * progress and stacks without acquiring monitors used by tick tasks. One per server; its thread starts with the first
 * watched wave and ends with {@link #close}.
 */
public final class WaveDiagnostics implements AutoCloseable {
    private static final long POLL_MILLIS = 100;
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_STACKS = 8;
    private static final int MAX_FRAMES = 12;

    /** A region task carrying a registry label for detailed slow-wave reports. */
    public record NamedTask(String label, Runnable action) implements Runnable {

        @Override
        public void run() {
            this.action.run();
        }
    }

    /** What one thread runs of a watched wave. */
    private static final class Progress {
        private final @Nullable Region region;

        /** The running task's label; null without detailed labels. Written by the thread, read by the watchdog. */
        private volatile @Nullable String task;

        private Progress(@Nullable Region region) {
            this.region = region;
        }
    }

    /** One watched wave, until {@link #close}. */
    public final class Watch implements AutoCloseable {
        private final Stage stage;
        private final int isolation;
        private final long thresholdNanos = WaveDiagnostics.this.thresholdNanos;
        private final boolean detailed = WaveDiagnostics.this.detailed;
        private final long started = WaveDiagnostics.this.clock.getAsLong();
        private final Map<Thread, Progress> running = new ConcurrentHashMap<>();
        private volatile boolean closed;

        private Watch(Stage stage, int isolation) {
            this.stage = stage;
            this.isolation = isolation;
        }

        /** Wraps only monitored waves, leaving the worker pool's normal task loop untouched. */
        public List<Runnable> wrap(List<? extends Runnable> tasks) {
            List<Runnable> wrapped = new ArrayList<>(tasks.size());
            for (Runnable task : tasks) {
                wrapped.add(() -> this.runTask(task));
            }
            return wrapped;
        }

        private void runTask(Runnable task) {
            Thread thread = Thread.currentThread();
            Progress progress = new Progress(task instanceof Region region ? region : null);
            this.running.put(thread, progress);
            try {
                if (this.detailed && task instanceof Region region) {
                    region.run(next -> progress.task =
                            next instanceof NamedTask named ? named.label() : next.getClass().getName());
                } else {
                    task.run();
                }
            } finally {
                this.running.remove(thread);
            }
        }

        private String describe(long now) {
            StringBuilder report = new StringBuilder("Vanadium slow wave: ").append(this.summary(now));
            int shown = 0;
            for (Thread thread : this.running.keySet()) {
                if (shown++ == MAX_STACKS) {
                    report.append("\nAdditional participant stacks omitted (limit ").append(MAX_STACKS).append(")");
                    break;
                }

                report.append("\n").append(thread.getName()).append(" [").append(thread.getState()).append("] ")
                        .append(this.activity(thread));
                StackTraceElement[] frames = thread.getStackTrace();
                for (int i = 0; i < Math.min(MAX_FRAMES, frames.length); i++) {
                    report.append("\n  at ").append(frames[i]);
                }
            }
            return report.toString();
        }

        /** Stage, isolation, time since the wave started and participants running its tasks. */
        String summary() {
            return this.summary(WaveDiagnostics.this.clock.getAsLong());
        }

        private String summary(long now) {
            return String.format(Locale.ROOT,
                    "stage=%s isolation=%d chunks elapsed=%.0fms; active participants=%d",
                    this.stage, this.isolation, (now - this.started) / 1e6, this.running.size());
        }

        /**
         * What {@code thread} runs of this wave: its region and, with detailed labels, its task; empty if it runs none.
         */
        String activity(Thread thread) {
            Progress progress = this.running.get(thread);
            if (progress == null) {
                return "";
            }

            String region = progress.region != null ? "region=" + progress.region : "";
            String task = progress.task;
            return task != null ? region + " task=" + task : region;
        }

        @Override
        public void close() {
            this.closed = true;
            if (WaveDiagnostics.this.current == this) {
                WaveDiagnostics.this.current = null;
            }
        }
    }

    private final Consumer<String> reporter;
    private final LongSupplier clock;

    /** Whether a thread of its own polls. */
    private final boolean automatic;

    private @Nullable ScheduledExecutorService executor;
    private @Nullable ScheduledFuture<?> polling;

    /** 0 while the watchdog is off. */
    private long thresholdNanos;
    private boolean detailed;

    /** Written by the server thread, read by any. */
    private volatile @Nullable Watch current;

    /** When the latest report was made, if one was {@link #reported}. The polling thread's. */
    private boolean reported;
    private long lastReport;

    public WaveDiagnostics(Consumer<String> reporter) {
        this.reporter = reporter;
        this.clock = System::nanoTime;
        this.automatic = true;
    }

    /** For tests, which call {@link #poll} themselves. */
    WaveDiagnostics(Consumer<String> reporter, LongSupplier clock) {
        this.reporter = reporter;
        this.clock = clock;
        this.automatic = false;
    }

    /**
     * How long a wave may take before it is reported; 0 turns the watchdog off. Server thread, between waves, as
     * {@link #setDetailed}.
     */
    public void setThreshold(int millis) {
        this.thresholdNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, millis));
        if (this.thresholdNanos == 0 && this.polling != null) {
            this.polling.cancel(false);
            this.polling = null;
        }
    }

    /** Whether reports also name the task that a region runs. */
    public void setDetailed(boolean detailed) {
        this.detailed = detailed;
    }

    /** Whether the next waves' tasks are worth naming ({@link NamedTask}). */
    public boolean isDetailed() {
        return this.thresholdNanos > 0 && this.detailed;
    }

    /** Watches the wave that is about to start; null while the watchdog is off. */
    public @Nullable Watch watch(Stage stage, int isolation) {
        if (this.thresholdNanos == 0) {
            return null;
        }

        if (this.automatic && this.polling == null) {
            if (this.executor == null) {
                this.executor = Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().daemon().name("Vanadium-Wave-Watchdog").factory());
            }
            this.polling = this.executor.scheduleWithFixedDelay(
                    this::poll, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
        }
        Watch watch = new Watch(stage, isolation);
        this.current = watch;
        return watch;
    }

    /** The wave being watched, or null when none runs or monitoring is off. Any thread. */
    @Nullable Watch watched() {
        Watch watch = this.current;
        return watch == null || watch.closed ? null : watch;
    }

    /** Called only by the watchdog (or by deterministic tests using an injected clock). */
    void poll() {
        Watch watch = this.watched();
        if (watch == null) {
            return;
        }

        long now = this.clock.getAsLong();
        if (now - watch.started < watch.thresholdNanos
                || this.reported && now - this.lastReport < REPORT_INTERVAL_NANOS) {
            return;
        }

        String report = watch.describe(now);
        if (watch.closed) {
            return;
        }

        this.reported = true;
        this.lastReport = now;
        this.reporter.accept(report);
    }

    /** With the server. */
    @Override
    public void close() {
        Watch watch = this.current;
        if (watch != null) {
            watch.close();
        }
        if (this.executor != null) {
            this.executor.close();
        }
        this.polling = null;
        this.executor = null;
        this.thresholdNanos = 0;
    }
}
