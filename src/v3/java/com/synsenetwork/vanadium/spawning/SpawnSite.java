package com.synsenetwork.vanadium.spawning;

/**
 * A block where the captured terrain has room for some monster, with ground below it. Which one it is, and whether it
 * may be there, is for the host to say.
 *
 * @param x    of the block, as {@code y} and {@code z}
 * @param step the place in its pack, from 0 on. A pack of four has the steps up to 3, also if nobody can stand there
 */
record SpawnSite(int x, int y, int z, int step) {
}
