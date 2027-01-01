package com.synsenetwork.vanadium.demand;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Plans the newest {@link DemandRequest} of one {@link DemandSource}, on any worker. It reads nothing else. Requests
 * that come while it plans replace each other.
 */
final class DemandTurn implements Turn {
    /** Installs the plans. It may sleep until its next tick, so each plan wakes it. */
    private final Thread host;
    private final DemandGate gate;
    private final LongAdder plannedByTurns;
    private final LongAdder refused;

    /** Written by the host. Null before the first request. */
    private final AtomicReference<@Nullable DemandRequest> requested = new AtomicReference<>();

    /** Written by the turn, and emptied by the host, which also writes here what it had to plan itself. */
    private final AtomicReference<@Nullable DemandChange> planned = new AtomicReference<>();

    /** The turn's own: what it planned last. */
    private @Nullable DemandRequest answered;

    DemandTurn(Thread host, DemandGate gate, LongAdder plannedByTurns, LongAdder refused) {
        this.host = host;
        this.gate = gate;
        this.plannedByTurns = plannedByTurns;
        this.refused = refused;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        DemandRequest request = this.requested.get();
        if (request == null || request == this.answered) {
            return;
        }

        DemandChange change = request.plan();
        this.answered = request;
        this.plannedByTurns.increment();
        ChunkSquare target = request.target();
        if (target != null) {
            this.gate.planned(target.centreX(), target.centreZ());
        }
        this.answer(change);
        LockSupport.unpark(this.host);
    }

    /** Host. The turn needs a signal after it. */
    void request(DemandRequest request) {
        this.requested.set(request);
    }

    /** The turn, or the host for a plan that no turn makes. An earlier one that nobody has taken is obsolete. */
    void answer(DemandChange change) {
        if (this.planned.getAndSet(change) != null) {
            this.refused.increment();
        }
    }

    /** Host. A plan that wasn't taken yet, which can be that of an earlier request. Null if there is none. */
    @Nullable DemandChange takePlanned() {
        // Most calls find nothing, and only have to read.
        return this.planned.get() == null ? null : this.planned.getAndSet(null);
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        DemandRequest request = this.requested.get();
        return "the chunks that players need" + (request == null || request.target() == null
                ? "" : " around chunk " + request.target().centreX() + ", " + request.target().centreZ());
    }
}
