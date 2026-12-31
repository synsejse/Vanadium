package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.FixtureProperties;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Checks that need real server ticks. Each step runs at the end of a tick until it returns true; a step that throws, or
 * a sequence that outlasts its budget of ticks, fails the live run. Sprinting takes away the normal 50 ms between
 * ticks, not what the ticks wait for: callbacks, chunk work and completion barriers.
 *
 * <p>Each step's ticks and time are logged when it is done ({@code LIVE_STEP_DONE}), and each {@link #phase}'s totals
 * when its last step is ({@code LIVE_PHASE_DONE}): a step's time runs from the end of the tick that finished the one
 * before it.
 */
final class TickedChecks {
    private static final int MAX_BUDGET = 100_000;
    private static final int FORCING_TICKS = 150;

    /** @param isPaced whether the server doesn't sprint while the step waits */
    private record Step(String phase, String label, boolean isPaced, BooleanSupplier run) {
    }

    private final MinecraftServer server;
    private final int budget = FixtureProperties.integer("vanadium.live.ticks");
    private final boolean sprints = FixtureProperties.flag("vanadium.live.sprint");
    private final List<Step> steps = new ArrayList<>();

    /** Of the steps that are added next. */
    private String phase;

    /** Of the step that runs next. */
    private int index;
    private int ticks;
    private boolean isDone;
    private long startNanos;
    private long stepStartNanos;
    private int stepTicks;
    private long phaseStartNanos;
    private int phaseTicks;
    private int phasePacedTicks;
    private int phaseSteps;

    TickedChecks(MinecraftServer server) {
        if (this.budget < 1 || this.budget > MAX_BUDGET) {
            throw new IllegalArgumentException("live.ticks must be between 1 and " + MAX_BUDGET);
        }

        this.server = server;
    }

    /** Adds the steps of a class, which are a phase in the timing log. */
    void phase(String name, Consumer<TickedChecks> schedule) {
        this.phase = name;
        schedule.accept(this);
    }

    /** Two steps: the chunks are kept loaded from now on, and tick entities. */
    void forceChunks(String what, ServerLevel level, List<ChunkPos> chunks) {
        this.then(what + ": force chunks", () -> {
            for (ChunkPos chunk : chunks) {
                level.setChunkForced(chunk.x(), chunk.z(), true);
            }
        });
        this.awaitAsync(what + ": the chunks to tick entities", FORCING_TICKS, () -> chunks.stream().allMatch(chunk ->
                level.isPositionEntityTicking(chunk.getWorldPosition())));
    }

    /** A step that is done after one tick. */
    void then(String label, Runnable action) {
        this.until(label, () -> {
            action.run();
            return true;
        });
    }

    /** As {@link #then}, but at 20 TPS, with a wait after the tick. */
    void thenPaced(String label, Runnable action) {
        this.awaitAsync(label, 1, () -> {
            action.run();
            return true;
        });
    }

    void until(String label, BooleanSupplier step) {
        this.steps.add(new Step(this.phase, label, false, step));
    }

    /** Waits for the condition, up to so many ticks. */
    void await(String label, int ticks, BooleanSupplier condition) {
        this.steps.add(new Step(this.phase, label, false, this.timed(label, ticks, condition)));
    }

    /** As {@link #await}, but at 20 TPS: files and chunk tickets need time to make progress, not only ticks. */
    void awaitAsync(String label, int ticks, BooleanSupplier condition) {
        this.steps.add(new Step(this.phase, label, true, this.timed(label, ticks, condition)));
    }

    private BooleanSupplier timed(String label, int ticks, BooleanSupplier condition) {
        return new BooleanSupplier() {
            private int waited;

            @Override
            public boolean getAsBoolean() {
                check(++this.waited <= ticks, "timed out waiting for " + label);
                return condition.getAsBoolean();
            }
        };
    }

    /** Runs all steps from the next tick on, one per tick at most, so that each sees the tick after the one before. */
    void start(Runnable onDone) {
        this.startNanos = System.nanoTime();
        this.stepStartNanos = this.startNanos;
        this.phaseStartNanos = this.startNanos;
        this.paceNextStep();
        System.out.println("LIVE_TICKS_START budget=" + this.budget + " sprint=" + this.sprints
                + " steps=" + this.steps.size());
        ServerTickEvents.END_SERVER_TICK.register(current -> {
            if (current == this.server && !this.isDone) {
                this.endTick(onDone);
            }
        });
    }

    private void endTick(Runnable onDone) {
        this.ticks++;
        check(this.ticks <= this.budget, () -> "the checks did not finish within " + this.budget + " ticks (at "
                + (this.index < this.steps.size() ? this.steps.get(this.index).label : "the end") + ")");
        if (this.index < this.steps.size()) {
            this.runStep(this.steps.get(this.index));
            return;
        }

        this.isDone = true;
        System.out.println("LIVE_TICKS_DONE ticks=" + this.ticks + " budget=" + this.budget
                + " elapsedMs=" + (System.nanoTime() - this.startNanos) / 1_000_000);
        onDone.run();
    }

    private void runStep(Step step) {
        this.stepTicks++;
        boolean isFinished;
        try {
            isFinished = step.run.getAsBoolean();
        } catch (Throwable e) {
            throw new IllegalStateException("failed at '" + step.label + "' (server tick "
                    + this.server.getTickCount() + ")", e);
        }
        if (!isFinished) {
            return;
        }

        long now = System.nanoTime();
        System.out.println("LIVE_STEP_DONE phase=" + step.phase + " ticks=" + this.stepTicks
                + " paced=" + step.isPaced + " elapsedMs=" + millis(now - this.stepStartNanos)
                + " step='" + step.label + "'");
        this.phaseTicks += this.stepTicks;
        if (step.isPaced) {
            this.phasePacedTicks += this.stepTicks;
        }
        this.phaseSteps++;
        this.stepStartNanos = now;
        this.stepTicks = 0;
        this.index++;
        if (this.index == this.steps.size() || !this.steps.get(this.index).phase.equals(step.phase)) {
            this.endPhase(step.phase, now);
        }
        this.paceNextStep();
    }

    private void endPhase(String ended, long now) {
        System.out.println("LIVE_PHASE_DONE " + ended + " steps=" + this.phaseSteps + " ticks=" + this.phaseTicks
                + " pacedTicks=" + this.phasePacedTicks + " elapsedMs=" + millis(now - this.phaseStartNanos));
        this.phaseStartNanos = now;
        this.phaseTicks = 0;
        this.phasePacedTicks = 0;
        this.phaseSteps = 0;
    }

    private void paceNextStep() {
        if (!this.sprints) {
            return;
        }

        ServerTickRateManager manager = this.server.tickRateManager();
        if (this.index < this.steps.size() && this.steps.get(this.index).isPaced) {
            if (manager.isSprinting()) {
                manager.stopSprinting();
            }
        } else if (!manager.isSprinting()) {
            manager.requestGameToSprint(this.budget - this.ticks + 2);
        }
    }

    private static String millis(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1e6);
    }
}
