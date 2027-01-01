package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainView;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

/**
 * What the {@link BlastTurn}s of one level share: the captured terrain, and for each worker the tables that it traces
 * with. Turns on different workers never touch the same table.
 */
final class BlastTracer {
    /**
     * One worker's.
     *
     * @param plan only there to read the terrain. It is never published: the host compares every block that the rays
     *             met with the live one, which also finds sections that were read at different moments
     */
    private record Tools(BlastRays rays, Plan plan, TerrainView terrain) {
    }

    private final List<Tools> tools = new ArrayList<>();
    private final LongAdder traced = new LongAdder();
    private volatile BlastGate gate = BlastGate.OPEN;

    /**
     * @param terrain what a plan may read, for as long as the plan is used
     * @param minY    the lowest block of the world
     * @param maxY    the highest block of the world
     */
    BlastTracer(Publications publications, int workers, Function<Plan, TerrainView> terrain, BlastMaterials materials,
                int minY, int maxY) {
        for (int i = 0; i < workers; i++) {
            Plan plan = publications.newPlan();
            this.tools.add(new Tools(new BlastRays(materials, minY, maxY), plan, terrain.apply(plan)));
        }
    }

    /** Any thread. */
    void setGate(BlastGate gate) {
        this.gate = gate;
    }

    /** How many blasts were traced. Any thread. */
    long traced() {
        return this.traced.sum();
    }

    /** On that worker. Null if terrain is missing, which has been asked for then. */
    @Nullable BlastTargets trace(BlastOrigin origin, int worker) {
        Tools own = this.tools.get(worker);
        BlastTargets targets = own.rays.trace(origin, own.terrain);
        // Lets go of the images.
        own.plan.clear();
        if (targets != null) {
            this.gate.traced(origin);
            this.traced.increment();
        }
        return targets;
    }
}
