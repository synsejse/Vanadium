package com.synsenetwork.vanadium.streaming;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

/**
 * One loaded chunk on its way to the players who need it, with at most one copy that is encoded or being encoded.
 * {@link ChunkStreams} decides when. What a chunk is made of is left to {@link LevelChunkStream}, so that tests need no
 * level. Server thread.
 */
abstract class ChunkStream {
    private record Preparation(ChunkTurn turn, TurnHandle handle) {
    }

    private final long position;

    /** Null while there is no copy. */
    private @Nullable Preparation preparation;

    /** How many copies in a row were out of date when a player could have got them. */
    private int refusals;

    /** When a player last needed it, in the ticks of {@link ChunkStreams}. */
    private long usedAt;

    /** @param position the chunk's, packed */
    ChunkStream(long position) {
        this.position = position;
    }

    /** Copies the chunk as it is, for a turn to encode, and remembers for {@link #isCurrent} which state that is. */
    abstract RecordedSections capture();

    /** Whether the live chunk still is what {@link #capture} last copied. */
    abstract boolean isCurrent();

    /** Begins with a copy of the chunk. Returns false if the pool has no place for its turn. */
    final boolean begin(TurnPool pool, int home, StreamingGate gate) {
        ChunkTurn turn = new ChunkTurn(this.position, this.capture(), gate);
        TurnHandle handle = pool.admit(TurnPriority.SESSION, home, turn);
        if (handle == null) {
            return false;
        }

        this.preparation = new Preparation(turn, handle);
        handle.signal();
        return true;
    }

    final boolean hasBegun() {
        return this.preparation != null;
    }

    /** The sections of the copy, or null if there is none or its turn isn't over. They can be out of date. */
    final byte @Nullable [] encoded() {
        Preparation current = this.preparation;
        return current == null ? null : current.turn.encoded();
    }

    /** Drops the copy. A turn that has begun with it ends, and nobody gets its result. */
    final void drop() {
        Preparation dropped = this.preparation;
        if (dropped != null) {
            this.preparation = null;
            dropped.handle.retire();
        }
    }

    final int refusals() {
        return this.refusals;
    }

    final void setRefusals(int refusals) {
        this.refusals = refusals;
    }

    final long usedAt() {
        return this.usedAt;
    }

    final void setUsedAt(long tick) {
        this.usedAt = tick;
    }
}
