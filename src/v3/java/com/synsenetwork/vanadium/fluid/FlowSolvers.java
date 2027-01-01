package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.LongAdder;

/** What the {@link FlowTurn}s of one level share: the way to the captured terrain. */
final class FlowSolvers {
    /** What a plan may read. The owner has another turn once a section that it missed is there. */
    @FunctionalInterface
    interface CapturedTerrain {
        TerrainView view(Plan plan, TurnHandle owner);
    }

    /**
     * One worker's each, only there to read the terrain. They are never published: the host compares every block that a
     * flow looked at with the live one, which also finds sections that were read at different moments.
     */
    private final Plan[] plans;
    private final CapturedTerrain terrain;
    private final int minY;
    private final int maxY;

    private final LongAdder solved = new LongAdder();
    private volatile FlowGate gate = FlowGate.OPEN;

    /**
     * @param minY the lowest block of the world
     * @param maxY the highest block of the world
     */
    FlowSolvers(Publications publications, int workers, CapturedTerrain terrain, int minY, int maxY) {
        this.plans = new Plan[workers];
        for (int i = 0; i < workers; i++) {
            this.plans[i] = publications.newPlan();
        }
        this.terrain = terrain;
        this.minY = minY;
        this.maxY = maxY;
    }

    int minY() {
        return this.minY;
    }

    int maxY() {
        return this.maxY;
    }

    /** Any thread. */
    void setGate(FlowGate gate) {
        this.gate = gate;
    }

    /** How many flows were solved. Any thread. */
    long solved() {
        return this.solved.sum();
    }

    /** On that worker. Null if terrain is missing, for which the owner waits then. */
    @Nullable SolvedFlows solve(FlowTurn turn, TurnHandle owner, int worker) {
        Plan plan = this.plans[worker];
        SolvedFlows flows = new FlowSolver(turn.flows(), turn.rules(), this.terrain.view(plan, owner), this.minY,
                this.maxY).solve();
        // Lets go of the images.
        plan.clear();
        if (flows != null) {
            this.gate.solved(turn.section());
            this.solved.add(flows.count());
        }
        return flows;
    }
}
