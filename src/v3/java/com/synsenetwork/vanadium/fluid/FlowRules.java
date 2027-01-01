package com.synsenetwork.vanadium.fluid;

/**
 * What flows in a level depend on apart from its blocks. A result only counts if these are still the level's. Any
 * thread.
 *
 * @param materials the same object until the server reloads its tags
 */
record FlowRules(FluidMaterials materials, Spread water, Spread lava) {
    /**
     * @param dropOff       what the fluid loses with each block to the side
     * @param slopeDistance how many blocks from its first step it looks for a way down
     * @param makesSources  whether two sources make a third one between them
     */
    record Spread(int dropOff, int slopeDistance, boolean makesSources) {
    }

    /** Whether the fluids look no further than {@link FlowSolver} can. A mod may have changed that. */
    boolean areSupported() {
        return this.water.slopeDistance <= FlowSolver.MAX_SLOPE_DISTANCE
                && this.lava.slopeDistance <= FlowSolver.MAX_SLOPE_DISTANCE;
    }
}
