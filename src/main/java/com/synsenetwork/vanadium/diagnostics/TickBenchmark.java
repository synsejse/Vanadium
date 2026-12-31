package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Counts how many ticks fit in a second, for {@code /vanadium benchmark}: vanilla's tick sprint, one run at a time. A
 * finished one is published ({@link PerformanceResults}) and reported to whom asked for it. One per server, on its
 * thread.
 */
public final class TickBenchmark {
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** A running benchmark. */
    private static final class Run {
        private final CommandSourceStack source;
        private final long durationNanos;
        private final long startNanos = System.nanoTime();
        private int ticks;

        /** The best window of about a second is reported next to the average. */
        private long windowStartNanos = this.startNanos;
        private int windowTicks;
        private int peakWindowTicks;

        private Run(CommandSourceStack source, int seconds) {
            this.source = source;
            this.durationNanos = TimeUnit.SECONDS.toNanos(seconds);
        }

        private void countTick(long now) {
            this.ticks++;
            this.windowTicks++;
            if (now - this.windowStartNanos >= WINDOW_NANOS) {
                this.peakWindowTicks = Math.max(this.peakWindowTicks, this.windowTicks);
                this.windowStartNanos = now;
                this.windowTicks = 0;
            }
        }
    }

    private final MinecraftServer server;
    private final TickScheduler scheduler;
    private @Nullable Run active;

    /** The report of the last run that finished, or null. */
    private @Nullable Component completed;

    public TickBenchmark(MinecraftServer server, TickScheduler scheduler) {
        this.server = server;
        this.scheduler = scheduler;
    }

    /** Whether the server's sprint belongs to a benchmark. */
    public boolean isActive() {
        return this.active != null;
    }

    /** Starts the benchmark; false if one is already running or the server is already sprinting. */
    public boolean start(CommandSourceStack source, int seconds) {
        if (this.isActive() || this.server.tickRateManager().isSprinting()) {
            return false;
        }

        this.active = new Run(source, seconds);
        this.server.tickRateManager().requestGameToSprint(Integer.MAX_VALUE);
        return true;
    }

    public void endTick() {
        Run run = this.active;
        if (run == null) {
            return;
        }

        long now = System.nanoTime();
        run.countTick(now);
        if (now - run.startNanos >= run.durationNanos || !this.server.tickRateManager().isSprinting()) {
            this.finish(run, now);
        }
    }

    private void finish(Run run, long now) {
        // While it is still active, which mutes vanilla's report.
        this.server.tickRateManager().stopSprinting();
        this.active = null;

        double seconds = (now - run.startNanos) / 1e9;
        int peak = Math.max(run.peakWindowTicks, run.windowTicks);
        JsonObject result = new JsonObject();
        result.addProperty("requestedSeconds", run.durationNanos / 1e9);
        result.addProperty("seconds", seconds);
        result.addProperty("ticks", run.ticks);
        result.addProperty("avgTps", run.ticks / seconds);
        result.addProperty("peakTps", peak);
        String summary = String.format(Locale.ROOT,
                "%.1f TPS uncapped average · %d ticks in %.1fs · best ~1s window %d ticks",
                run.ticks / seconds, run.ticks, seconds, peak);
        this.completed = PerformanceResults.report(run.source, this.scheduler, "benchmark", summary, result);
    }

    public Component lastReport() {
        return this.completed != null
                ? this.completed
                : Component.literal("Vanadium: no completed benchmark for this server");
    }
}
