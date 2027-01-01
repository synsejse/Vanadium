package com.synsenetwork.vanadium.light;

import org.jspecify.annotations.Nullable;

/** One server's table of the blocks as light sees them, and a {@link LightSolver} for each worker that needs one. */
public final class LightSolvers {
    private final LightMaterials materials;

    /** Each place belongs to its worker, which fills it with its first tile. The first worker's is never empty. */
    private final @Nullable LightSolver[] solvers;

    /** Once the registries are frozen. Takes a while, so before the first tick. */
    public LightSolvers(int workers) {
        this(LightMaterials.ofRegisteredBlocks(), workers);
    }

    LightSolvers(LightMaterials materials, int workers) {
        this.materials = materials;
        this.solvers = new LightSolver[workers];
        // Loads the class here. Workers that begin at the same time would wait for the first one to do it.
        this.solvers[0] = new LightSolver(materials);
    }

    LightMaterials materials() {
        return this.materials;
    }

    /** On that worker. */
    LightSolver of(int worker) {
        LightSolver solver = this.solvers[worker];
        if (solver == null) {
            solver = new LightSolver(this.materials);
            this.solvers[worker] = solver;
        }
        return solver;
    }
}
