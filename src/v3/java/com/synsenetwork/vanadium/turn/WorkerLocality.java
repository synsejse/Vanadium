package com.synsenetwork.vanadium.turn;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * What one worker of a pool with a {@link WorkerPlacement} knows of the others: who is on its NUMA node, and in which
 * order it searches them for work. It also counts the turns that it took from other nodes.
 */
final class WorkerLocality {
    private final int[] searchOrder;
    /** By worker, whether it is on another node. */
    private final boolean[] remote;

    /** By priority. Only the worker writes, and reports read. */
    private final AtomicLongArray remoteTurns = new AtomicLongArray(TurnPriority.values().length);

    WorkerLocality(int worker, WorkerPlacement placement) {
        int workers = placement.workerCount();
        this.searchOrder = new int[workers];
        this.remote = new boolean[workers];

        int local = 0;
        int localsBefore = 0;
        for (int i = 0; i < workers; i++) {
            int other = (worker + i) % workers;
            if (placement.node(other) != placement.node(worker)) {
                this.remote[other] = true;
                continue;
            }

            this.searchOrder[local++] = other;
            if (other < worker) {
                localsBefore++;
            }
        }

        // The workers of a node begin at different ones of the others, so that they don't all go to the same first.
        int remotes = workers - local;
        int index = 0;
        for (int other = 0; other < workers; other++) {
            if (this.remote[other]) {
                this.searchOrder[local + Math.floorMod(index - localsBefore, remotes)] = other;
                index++;
            }
        }
    }

    /** Whose shard a search looks at after so many others: first its own, then those of its node, then the rest. */
    int searched(int step) {
        return this.searchOrder[step];
    }

    /** For a turn that begins on this worker and has its home at another. Only on this worker. */
    void countAway(TurnHandle handle) {
        if (this.remote[handle.home()]) {
            int priority = handle.priority().ordinal();
            this.remoteTurns.setOpaque(priority, this.remoteTurns.getPlain(priority) + 1);
        }
    }

    /** Any thread. */
    long remoteTurns(TurnPriority priority) {
        return this.remoteTurns.getOpaque(priority.ordinal());
    }
}
