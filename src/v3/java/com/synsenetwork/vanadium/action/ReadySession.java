package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.player.ReadyMoves;

import java.util.concurrent.atomic.AtomicBoolean;

/** One connection's place in {@link ReadyActions}, which it has once at most. */
final class ReadySession implements ReadyMoves {
    private final ReadyActions ready;
    private final PredictedActions actions;
    private final AtomicBoolean announced = new AtomicBoolean();

    ReadySession(ReadyActions ready, PredictedActions actions) {
        this.ready = ready;
        this.actions = actions;
    }

    /** Once there is something to find. Any thread. */
    @Override
    public void announce() {
        if (this.announced.compareAndSet(false, true)) {
            this.ready.add(this);
        }
    }

    /** Server thread. */
    void advance() {
        // Cleared first: what comes from here on has the connection advance again.
        this.announced.set(false);
        this.actions.advance();
    }
}
