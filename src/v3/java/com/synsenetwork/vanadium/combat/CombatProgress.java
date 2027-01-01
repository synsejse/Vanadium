package com.synsenetwork.vanadium.combat;

/**
 * How many strikes of a level got how far since it started. The numbers are read one after the other, so they needn't
 * add up while players attack. Each submitted strike ends as one of the last four.
 *
 * @param submitted  clicks that were given to an attacker's turn
 * @param decided    blows that turns have published, on a worker
 * @param retried    attempts of turns that came to nothing because somebody else had changed what they depend on
 * @param landed     strikes that vanilla carried out with what a turn had decided, also those that hurt nobody because
 *                   of the target's cooldown
 * @param handedOver strikes that vanilla worked out itself: the turn was late, or the fighters had changed since
 * @param refused    strikes that did nothing: the target or the attacker was gone, too far away or dead, or the
 *                   attacker held something else
 * @param dropped    strikes that were still open when their attacker left the level or the level closed
 */
public record CombatProgress(long submitted, long decided, long retried, long landed, long handedOver, long refused,
                             long dropped) {
    /** Strikes that have ended, whichever way. */
    public long finished() {
        return this.landed + this.handedOver + this.refused + this.dropped;
    }
}
