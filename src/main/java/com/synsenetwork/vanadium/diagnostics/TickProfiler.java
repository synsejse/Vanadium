package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;

/**
 * Measures ticks as they come, for {@code /vanadium profile}: one capture at a time, which ends by itself. A finished
 * one is published ({@link PerformanceResults}) and reported to whom asked for it. One per server, on its thread.
 */
public final class TickProfiler {
    /** A running capture. */
    private static final class Capture {
        private final CommandSourceStack source;
        private final int requestedSeconds;
        private final TickProfile profile = new TickProfile();
        private final long startedAt = System.nanoTime();

        /** When the running tick began, or 0: the capture itself starts within a tick, which doesn't count. */
        private long tickStart;

        private Capture(CommandSourceStack source, int requestedSeconds) {
            this.source = source;
            this.requestedSeconds = requestedSeconds;
        }

        private boolean isOver(long now) {
            return now - this.startedAt >= TimeUnit.SECONDS.toNanos(this.requestedSeconds) || this.profile.isFull();
        }
    }

    private final TickScheduler scheduler;
    private @Nullable Capture active;

    /** The report of the last capture that finished, or null. */
    private @Nullable Component completed;

    public TickProfiler(TickScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /** Captures from the next tick on; false if a capture already runs. */
    public boolean start(CommandSourceStack source, int seconds) {
        if (this.active != null) {
            return false;
        }

        this.active = new Capture(source, seconds);
        return true;
    }

    public void beginTick() {
        if (this.active != null) {
            this.active.tickStart = System.nanoTime();
            this.scheduler.setProfile(this.active.profile);
        }
    }

    public void endTick() {
        Capture capture = this.active;
        if (capture == null || capture.tickStart == 0) {
            return;
        }

        long now = System.nanoTime();
        capture.profile.recordTick(now - capture.tickStart);
        capture.tickStart = 0;
        if (capture.isOver(now)) {
            this.stop();
        }
    }

    /** Ends the running capture and reports it; false if none runs. */
    public boolean stop() {
        Capture capture = this.active;
        if (capture == null) {
            return false;
        }

        this.scheduler.setProfile(null);
        this.active = null;

        double seconds = (System.nanoTime() - capture.startedAt) / 1e9;
        JsonObject result = new JsonObject();
        result.addProperty("requestedSeconds", capture.requestedSeconds);
        result.addProperty("seconds", seconds);
        result.add("profile", capture.profile.toJson());
        this.completed = PerformanceResults.report(capture.source, this.scheduler, "profile",
                capture.profile.summary(seconds), result);
        return true;
    }

    public Component lastReport() {
        return this.completed != null
                ? this.completed
                : Component.literal("Vanadium: no completed profile for this server");
    }
}
