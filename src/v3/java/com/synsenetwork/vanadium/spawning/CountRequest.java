package com.synsenetwork.vanadium.spawning;

import org.jspecify.annotations.Nullable;

/**
 * What has changed since the request before, and who the next {@link SpawnCensus} is for. Nobody changes the arrays.
 *
 * @param revision one more than that of the request before
 * @param columns  packed positions of the chunks that changed, each once
 * @param counts   theirs, in the same order; null for a chunk without counted mobs
 */
record CountRequest(long revision, long[] columns, @Nullable ColumnCount[] counts, PlayerSpots players) {
}
