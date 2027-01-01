package com.synsenetwork.vanadium.spawning;

/**
 * What a worker has found for one {@link SpawnStart}. Nobody changes the arrays.
 *
 * @param start the index of the start in its request
 * @param packs each with at least one site, in the order of their steps
 */
record SpawnCluster(int start, SpawnSite[][] packs) {
}
