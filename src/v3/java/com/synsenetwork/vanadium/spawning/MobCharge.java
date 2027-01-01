package com.synsenetwork.vanadium.spawning;

/**
 * What one mob adds to the spawn costs around it, in biomes that have them.
 *
 * @param x      of the block, as {@code y} and {@code z}
 * @param charge in the unit of the biome's spawn costs, never 0
 */
record MobCharge(int x, int y, int z, double charge) {
}
