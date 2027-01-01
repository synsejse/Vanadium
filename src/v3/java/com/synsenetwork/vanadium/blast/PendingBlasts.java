package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The blasts of one level that wait, each with a {@link BlastTurn} of its own or queued for one. None depends on
 * another: one whose trace takes long keeps one place, and one that met missing terrain gives its place up and goes to
 * the end of the queue. A blast whose TNT doesn't ask in a tick is forgotten with its trace, and asks anew if it comes
 * back.
 *
 * <p>Host. Knows the TNT only as a key, so that tests need no level.
 *
 * @param <T> the TNT, by identity
 */
final class PendingBlasts<T> implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** How many blasts have a turn or its result at a time. Chosen, not measured. */
    static final int MAX_TRACES = 128;

    private final BlastTracer tracer;
    private final TurnPool pool;

    private final Reference2ObjectOpenHashMap<T, PendingBlast> blasts = new Reference2ObjectOpenHashMap<>();

    /** Those of {@link #blasts} that need a turn, the oldest first. */
    private final ReferenceLinkedOpenHashSet<PendingBlast> queue = new ReferenceLinkedOpenHashSet<>();

    /** How many have a {@link PendingBlast#trace}. */
    private int traces;

    private long tick;
    private boolean warnedOfFullPool;

    PendingBlasts(BlastTracer tracer, TurnPool pool) {
        this.tracer = tracer;
        this.pool = pool;
    }

    /** The TNT's blast, which lasts for another tick then, or null if it has none yet. */
    @Nullable PendingBlast ask(T tnt) {
        PendingBlast blast = this.blasts.get(tnt);
        if (blast != null) {
            blast.lastTick = this.tick;
        }
        return blast;
    }

    void add(T tnt, BlastOrigin origin) {
        PendingBlast blast = new PendingBlast(origin);
        blast.lastTick = this.tick;
        this.blasts.put(tnt, blast);
        this.queue.add(blast);
    }

    /** Drops the blast's result. It gets another turn, after those that wait already, or vanilla's search. */
    void traceAgain(PendingBlast blast, BlastOrigin origin) {
        this.endTrace(blast);
        blast.origin = origin;
        blast.postponed = false;
        this.queue.add(blast);
    }

    /** When the TNT explodes. */
    void remove(T tnt) {
        PendingBlast blast = this.blasts.remove(tnt);
        if (blast != null) {
            this.forget(blast);
        }
    }

    /** After all TNT has asked: forgets those that didn't, and gives turns to those that are queued. */
    void endTick() {
        ObjectIterator<PendingBlast> present = this.blasts.values().iterator();
        while (present.hasNext()) {
            PendingBlast blast = present.next();
            if (blast.lastTick != this.tick) {
                this.forget(blast);
                present.remove();
            }
        }

        while (this.traces < MAX_TRACES && !this.queue.isEmpty()) {
            PendingBlast next = this.queue.first();
            if (!this.send(next)) {
                break;
            }
            this.queue.removeFirst();
        }
        this.tick++;
    }

    private boolean send(PendingBlast blast) {
        BlastTurn turn = new BlastTurn(this.tracer, blast.origin);
        int home = Math.floorMod(HashCommon.mix(blast.origin.seed()), this.pool.workerCount());
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.pool.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("Vanadium's workers are full. Pending TNT waits for room to trace its explosion");
            }
            return false;
        }

        blast.trace = new PendingBlast.Trace(turn, handle);
        this.traces++;
        handle.signal();
        return true;
    }

    private void forget(PendingBlast blast) {
        this.endTrace(blast);
        this.queue.remove(blast);
    }

    /** A turn that runs goes on, but nobody looks at its result. */
    private void endTrace(PendingBlast blast) {
        if (blast.trace != null) {
            blast.trace.handle().retire();
            blast.trace = null;
            this.traces--;
        }
    }

    /** Forgets all of them without waiting for a turn. Calling it again does nothing. */
    @Override
    public void close() {
        this.blasts.values().forEach(this::forget);
        this.blasts.clear();
    }
}
