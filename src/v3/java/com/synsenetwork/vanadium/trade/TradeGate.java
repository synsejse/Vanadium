package com.synsenetwork.vanadium.trade;

import java.util.UUID;

/**
 * Called by every turn that has worked a trade or a selected offer out and not claimed anything yet. Only tests have
 * one that does something: it holds the turn of the player that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface TradeGate {
    TradeGate OPEN = _ -> {
    };

    /** On the turn's worker. Once per attempt. */
    void decided(UUID trader);
}
