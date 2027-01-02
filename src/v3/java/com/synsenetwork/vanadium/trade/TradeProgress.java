package com.synsenetwork.vanadium.trade;

/**
 * How many requests of a level's players to merchants got how far since it started: selected offers and taken results.
 * The numbers are read one after the other, so they needn't add up while players trade. Each submitted request ends as
 * one of the last three.
 *
 * @param submitted  requests that were given to a player's turn
 * @param decided    requests that turns have worked out and published, on a worker
 * @param retried    attempts of turns that came to nothing because what they depend on has changed or ended
 * @param installed  requests whose live menu and merchant got what a turn had decided
 * @param handedOver requests that vanilla has worked out, at least in part: the turn was late, something had changed,
 *                   or the merchant is out of reach
 * @param dropped    requests that were still open when their player left the level
 */
public record TradeProgress(long submitted, long decided, long retried, long installed, long handedOver,
                            long dropped) {
    /** Requests that have ended, whichever way. */
    public long finished() {
        return this.installed + this.handedOver + this.dropped;
    }
}
