package com.synsenetwork.vanadium.trade;

import org.jspecify.annotations.Nullable;

/**
 * One request on its way from the host to the player's turn and back. The host ends it exactly once, when it takes it
 * out of {@link TraderTurn#open}. What the turn publishes after that goes nowhere.
 */
final class OpenTrade {
    final TradeRequest request;

    /** A turn only uses its slots, which are final. */
    final TradeSession session;

    /** When it came, in {@link PublishedTrades}' count. */
    final long openedTick;
    final TradeGate gate;

    /** The host's alone. */
    final TradeHost host;

    /** Written once by the turn, after it was published. */
    volatile @Nullable TradeResult result;

    OpenTrade(TradeRequest request, TradeSession session, long openedTick, TradeGate gate, TradeHost host) {
        this.request = request;
        this.session = session;
        this.openedTick = openedTick;
        this.gate = gate;
        this.host = host;
    }

    /** Host. */
    boolean isDue() {
        return this.session.broken || this.result != null;
    }
}
