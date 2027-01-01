package com.synsenetwork.vanadium.menu;

/**
 * How many clicks of a level got how far since it started. The numbers are read one after the other, so they needn't
 * add up while players click. Each submitted click ends as one of the last three.
 *
 * @param submitted  clicks that were given to a viewer's turn
 * @param decided    clicks that turns have worked out and published, on a worker
 * @param retried    attempts of turns that came to nothing because somebody else had changed what they depend on
 * @param installed  clicks whose live slots got what a turn had decided
 * @param handedOver clicks that went to vanilla's handler without that: the turn was late, a slot had changed, or the
 *                   menu is out of reach
 * @param dropped    clicks that were still open when their viewer left the level
 */
public record MenuProgress(long submitted, long decided, long retried, long installed, long handedOver, long dropped) {
    /** Clicks that have ended, whichever way. */
    public long finished() {
        return this.installed + this.handedOver + this.dropped;
    }
}
