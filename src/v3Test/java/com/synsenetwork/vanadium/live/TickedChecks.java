package com.synsenetwork.vanadium.live;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Checks that need the server to go on meanwhile. Each step is asked at the end of a tick until it is done, so the
 * server thread never waits for one. A step that throws or takes longer than its limit fails the live run. The limits
 * only end a run that is stuck: what has to happen first is for the steps to say. Server thread.
 */
public final class TickedChecks {
    private record Step(String label, Duration limit, BooleanSupplier isDone) {
    }

    private final MinecraftServer server;
    private final Runnable onFailure;
    private final List<Step> steps = new ArrayList<>();

    /** Of the step that runs next. */
    private int index;
    private long stepStartNanos;

    /** @param onFailure lets go of what the steps hold, before the server goes down */
    public TickedChecks(MinecraftServer server, Runnable onFailure) {
        this.server = server;
        this.onFailure = onFailure;
    }

    /** A step that is done after one call. */
    public void then(String label, Runnable action) {
        this.await(label, Duration.ZERO, () -> {
            action.run();
            return true;
        });
    }

    public void await(String label, Duration limit, BooleanSupplier isDone) {
        this.steps.add(new Step(label, limit, isDone));
    }

    /** Runs all steps from the next tick on, one per tick at most, and then this. */
    public void start(Runnable onDone) {
        this.then("the end", onDone);
        this.stepStartNanos = System.nanoTime();
        ServerTickEvents.END_SERVER_TICK.register(current -> {
            if (current == this.server && this.index < this.steps.size()) {
                this.runStep(this.steps.get(this.index));
            }
        });
    }

    private void runStep(Step step) {
        try {
            if (!step.isDone.getAsBoolean()) {
                check(System.nanoTime() - this.stepStartNanos < step.limit.toNanos(),
                        () -> "not done within " + step.limit.toSeconds() + " s");
                return;
            }
        } catch (Throwable e) {
            this.onFailure.run();
            throw new IllegalStateException("failed at '" + step.label + "' (server tick "
                    + this.server.getTickCount() + ")", e);
        }

        long now = System.nanoTime();
        System.out.println("LIVE_STEP_DONE elapsedMs=" + (now - this.stepStartNanos) / 1_000_000
                + " step='" + step.label + "'");
        this.stepStartNanos = now;
        this.index++;
    }
}
