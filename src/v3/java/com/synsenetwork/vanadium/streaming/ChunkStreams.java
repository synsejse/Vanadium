package com.synsenetwork.vanadium.streaming;

import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Decides which chunks of a level are encoded, by which copy, and when a player gets one. All players who need a chunk
 * share its copy while it is up to date. It is dropped once nobody has asked for it for a while.
 *
 * <p>Never waits for a turn: a chunk whose turn isn't over is asked about again in the player's next batch. One per
 * level, which closes it. Server thread.
 */
final class ChunkStreams implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Copies at a time, which bounds their memory. Chosen, not measured. */
    static final int MAX_KEPT = 256;

    /** How long a copy is kept that nobody asks for, in ticks. Chosen, not measured. */
    static final int KEPT_TICKS = 40;

    /** So often in a row a copy may be out of date. Then the chunk changes faster than turns can follow. */
    static final int MAX_REFUSALS = 3;

    /** Chunks that are encoded ahead for one player. The same as vanilla's largest batch. */
    private static final int MAX_AHEAD = 64;

    /**
     * What one player is sent in this tick, and what is encoded for the next. It is offered the chunks that the player
     * lacks, the nearest first.
     */
    final class NextBatch {
        private final int limit;
        private final int ahead;
        private int chosen;

        /** Chunks for a later batch, encoded or not. */
        private int waiting;

        private NextBatch(int limit) {
            this.limit = limit;
            this.ahead = (int) Math.min(2L * limit, MAX_AHEAD);
        }

        boolean isFull() {
            return this.chosen >= this.limit && this.waiting >= this.ahead;
        }

        /**
         * Whether the chunk belongs into this batch. It then has to be sent before anything else happens to it. One
         * that isn't ready only takes a place among those for later, so that the chunks behind it overtake it.
         */
        boolean offer(ChunkStream stream) {
            if (this.chosen < this.limit && ChunkStreams.this.isReady(stream)) {
                this.chosen++;
                return true;
            }
            if (this.waiting < this.ahead && ChunkStreams.this.prepare(stream)) {
                this.waiting++;
                return false;
            }
            if (this.chosen > 0 || this.waiting > 0) {
                return false;
            }

            // There is no room for any chunk of this player, who must not wait until all others have theirs.
            if (ChunkStreams.this.builtByHost++ == 0) {
                LOGGER.warn("Preparing chunk packets on the server thread when the chunk queue is full");
            }
            this.chosen++;
            return true;
        }
    }

    private final TurnPool pool;

    /** Those that have begun, in the order of their last use. */
    private final ReferenceLinkedOpenHashSet<ChunkStream> kept = new ReferenceLinkedOpenHashSet<>();

    private StreamingGate gate = StreamingGate.OPEN;
    private int nextHome;
    private long now;
    private boolean closed;

    private long begun;
    private long sent;
    private long refused;
    private long builtByHost;

    ChunkStreams(TurnPool pool) {
        this.pool = pool;
    }

    /** For tests: every copy that is made from now on passes this gate. */
    void setGate(StreamingGate gate) {
        this.gate = gate;
    }

    StreamingProgress progress() {
        return new StreamingProgress(this.begun, this.sent, this.refused, this.builtByHost);
    }

    /** @param limit how many chunks the player may be sent in this tick, at least 1 */
    NextBatch nextBatch(int limit) {
        return new NextBatch(limit);
    }

    /** Once in each tick of the level: drops the copies that nobody needs any more. */
    void pump() {
        this.now++;
        while (!this.kept.isEmpty() && this.kept.first().usedAt() < this.now - KEPT_TICKS) {
            this.kept.removeFirst().drop();
        }
    }

    /** Whether the chunk can be sent now: with its copy, or without one if it changes too often for that. */
    private boolean isReady(ChunkStream stream) {
        if (stream.encoded() == null) {
            return false;
        }
        if (stream.isCurrent()) {
            stream.setRefusals(0);
            this.touch(stream);
            this.sent++;
            return true;
        }

        this.refused++;
        this.kept.remove(stream);
        stream.drop();
        int refusals = stream.refusals() + 1;
        if (refusals < MAX_REFUSALS) {
            stream.setRefusals(refusals);
            return false;
        }
        stream.setRefusals(0);
        if (this.builtByHost++ == 0) {
            LOGGER.warn("Preparing chunk packets on the server thread after {} consecutive changes during encoding",
                    MAX_REFUSALS);
        }
        return true;
    }

    /** Sees to it that the chunk has a copy. Returns false if there is no room for one. */
    private boolean prepare(ChunkStream stream) {
        if (!stream.hasBegun()) {
            if (this.closed || this.kept.size() >= MAX_KEPT && !this.makeRoom()) {
                return false;
            }
            if (!stream.begin(this.pool, this.nextHome, this.gate)) {
                return false;
            }
            this.nextHome = (this.nextHome + 1) % this.pool.workerCount();
            this.begun++;
        }

        this.touch(stream);
        return true;
    }

    private void touch(ChunkStream stream) {
        stream.setUsedAt(this.now);
        this.kept.addAndMoveToLast(stream);
    }

    /** Only drops what nobody asked for in this tick or the last: a player who waits asks in every tick. */
    private boolean makeRoom() {
        if (this.kept.first().usedAt() >= this.now - 1) {
            return false;
        }
        this.kept.removeFirst().drop();
        return true;
    }

    /** Drops all copies. The server thread encodes what is sent after it. Calling it again does nothing. */
    @Override
    public void close() {
        this.closed = true;
        this.kept.forEach(ChunkStream::drop);
        this.kept.clear();
    }
}
