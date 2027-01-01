package com.synsenetwork.vanadium.pickup;

/**
 * How many pickups of a level got how far since it started. The numbers are read one after the other, so they needn't
 * add up while players pick items up.
 *
 * @param submitted touches that were given to a player's turn
 * @param settled   of those, how many a turn has answered, on a worker; also with nothing moved
 * @param retried   attempts of turns that came to nothing because somebody else had changed what they depend on
 * @param projected transfers that the live player and drop got
 * @param discarded transfers that were published but not projected, because the live state had changed
 */
public record PickupProgress(long submitted, long settled, long retried, long projected, long discarded) {
}
