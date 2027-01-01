package com.synsenetwork.vanadium.turn;

/** Workers on made-up NUMA nodes, which really run wherever the system puts them. */
class FakePlacement implements WorkerPlacement {
    private final int[] nodes;

    /** @param nodes of each worker */
    FakePlacement(int... nodes) {
        this.nodes = nodes;
    }

    @Override
    public int workerCount() {
        return this.nodes.length;
    }

    @Override
    public int node(int worker) {
        return this.nodes[worker];
    }

    @Override
    public void enter(int worker) {
    }
}
