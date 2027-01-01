package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

/**
 * Owns the flows of one section that were sent together, until they are solved. That takes one turn on any worker, or
 * another one after terrain was missing. It changes nothing in the world and has no clock, so it also runs while the
 * game is frozen. {@link FluidTurns} installs the result.
 */
final class FlowTurn implements Turn {
    private final FlowSolvers solvers;
    private final long section;
    private final Flow[] flows;
    private final FlowRules rules;

    /** Null until they are solved. */
    private volatile @Nullable SolvedFlows solved;

    /**
     * @param section packed position
     * @param flows   all in the section. Nobody changes the array any more
     */
    FlowTurn(FlowSolvers solvers, long section, Flow[] flows, FlowRules rules) {
        this.solvers = solvers;
        this.section = section;
        this.flows = flows;
        this.rules = rules;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        SolvedFlows result = this.solvers.solve(this, handle, worker);
        if (result != null) {
            this.solved = result;
            handle.retire();
        }
    }

    long section() {
        return this.section;
    }

    Flow[] flows() {
        return this.flows;
    }

    FlowRules rules() {
        return this.rules;
    }

    /** Any thread. */
    @Nullable SolvedFlows solved() {
        return this.solved;
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return this.flows.length + " flows of water or lava in section " + SectionPos.of(this.section).toShortString();
    }
}
