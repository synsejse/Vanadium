package com.synsenetwork.vanadium.spawning;

/**
 * Where one attempt to spawn monsters begins: a block that the host has chosen in a chunk, as vanilla does.
 *
 * @param x    of the block, as {@code y} and {@code z}
 * @param seed decides where the packs go from there
 */
record SpawnStart(int x, int y, int z, long seed) {
}
