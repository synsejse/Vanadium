package com.synsenetwork.vanadium.poi;

/**
 * The probes of one level since it started that have ended.
 *
 * @param claimed     those after which the villager got its bed, job site or bell
 * @param refused     those whose place or way was no longer the one that was found, or taken by somebody else
 * @param unreachable those that found no way, or none in time
 * @param dropped     those whose villager died, left or needed no answer any more
 */
public record ProbeProgress(long claimed, long refused, long unreachable, long dropped) {
}
