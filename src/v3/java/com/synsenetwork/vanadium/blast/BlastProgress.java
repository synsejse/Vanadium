package com.synsenetwork.vanadium.blast;

/**
 * The primed TNT of one level since it started.
 *
 * @param traced         blasts whose rays a turn has traced; one that was traced again counts again
 * @param handedOver     those that took place with the blocks that a turn had found
 * @param refused        results that didn't count, because a block that could shield others came into the way of the
 *                       rays or something moved the TNT
 */
public record BlastProgress(long traced, long handedOver, long refused) {
}
