package com.synsenetwork.vanadium.demand;

import com.synsenetwork.vanadium.turn.TurnHandle;
import it.unimi.dsi.fastutil.longs.LongArrays;
import org.jspecify.annotations.Nullable;

/**
 * One chunk with players, on behalf of all who are in it. A source follows its last player to a chunk without one, and
 * otherwise ends with them. Who comes to the chunk afterwards gets another source, even while this one's chunks are
 * still counted. {@link PlayerDemand} owns it. Server thread.
 */
final class DemandSource {
    final DemandTurn turn;

    /** Null if the pool had no room. Then the server thread plans. */
    final @Nullable TurnHandle handle;

    /** How many are in the chunk. */
    int players;

    /** What its players need, or null before the first request and once it ends. */
    @Nullable ChunkSquare target;

    /** What the level's counts contain for it, or null if that is nothing. */
    @Nullable ChunkSquare installed;

    /** The newest request, or null if its answer is installed. */
    @Nullable DemandRequest requested;

    /** The number of the request that it has waited for since, whatever newer one replaced it. */
    long waitingSince;

    /** Packed positions in {@link #installed}, the nearest first. All before {@link #nextUnloaded} have a ticket. */
    private long[] loadingOrder = LongArrays.EMPTY_ARRAY;
    private int nextUnloaded;

    /** How many of its chunks got a ticket and aren't ready. */
    int loading;

    /** Whether {@link PlayerDemand} has it among those whose chunks get tickets. */
    boolean isLoadable;

    DemandSource(DemandTurn turn, @Nullable TurnHandle handle) {
        this.turn = turn;
        this.handle = handle;
    }

    DemandRequest createRequest() {
        return new DemandRequest(this.installed, this.target, this.loadingOrder, this.nextUnloaded);
    }

    boolean hasUnloaded() {
        return this.nextUnloaded < this.loadingOrder.length;
    }

    long nextUnloaded() {
        return this.loadingOrder[this.nextUnloaded++];
    }

    void setLoadingOrder(long[] loadingOrder) {
        this.loadingOrder = loadingOrder;
        this.nextUnloaded = 0;
    }

    void retire() {
        if (this.handle != null) {
            this.handle.retire();
        }
    }
}
