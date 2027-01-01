package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.phys.BlockHitResult;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Function;

/**
 * The turns of one flying arrow. Each traces the step that the host asked for last, on captured terrain. It changes
 * nothing in the world, and no other arrow waits for it: {@link ArrowTurns} carries the step out.
 *
 * <p>The plan notes which terrain the step was traced in. It is the turn's while the step isn't traced, and the host's
 * from then until it submits the next one.
 */
final class ArrowFlight implements Turn {
    private final UUID arrow;
    private final ArrowPaths paths;
    private final FlightGate gate;
    private final Plan plan;
    private final TerrainView terrain;

    /** Written by the host. */
    private volatile @Nullable FlightStep step;

    /**
     * @param arrow   for tests and reports
     * @param plan    this flight's own
     * @param terrain what a plan that depends on it may read
     */
    ArrowFlight(UUID arrow, ArrowPaths paths, FlightGate gate, Plan plan, Function<Plan, TerrainView> terrain) {
        this.arrow = arrow;
        this.paths = paths;
        this.gate = gate;
        this.plan = plan;
        this.terrain = terrain.apply(plan);
    }

    /**
     * Host, which signals the owner afterwards. Takes the place of a step that isn't traced yet: a turn that is at it
     * answers only that one.
     */
    void submit(FlightStep step) {
        this.step = step;
    }

    /** Host. What was submitted last. */
    @Nullable FlightStep step() {
        return this.step;
    }

    /** Host, once the last step is traced: whether all terrain that the turn saw is still like that. */
    boolean isCurrent() {
        return this.plan.isCurrent();
    }

    /**
     * Answers in one attempt. If the terrain changes meanwhile, the host finds out and lets vanilla search: an arrow
     * beside a machine that never rests would otherwise never get on.
     */
    @Override
    public void run(TurnHandle handle, int worker) {
        FlightStep step = this.step;
        if (step == null || step.isTraced()) {
            return;
        }

        this.plan.clear();
        BlockHitResult hit = this.paths.trace(step.from(), step.to(), this.terrain);
        this.gate.traced(this.arrow, hit);
        step.answer(hit);
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the flight of arrow " + this.arrow;
    }
}
