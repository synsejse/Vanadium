package com.synsenetwork.vanadium.spawning;

/**
 * One finished count of a level's mobs. Immutable, for any thread.
 *
 * @param revision of the {@link CountRequest} it answers; it has all that changed up to that one
 */
public record SpawnCensus(long revision, PlayerCaps caps, ChargeField charges) {
}
