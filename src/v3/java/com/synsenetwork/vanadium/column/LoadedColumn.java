package com.synsenetwork.vanadium.column;

/**
 * Published for as long as a chunk is loaded and its terrain may be read. Its image's life tells two loads of the same
 * chunk apart. Any thread.
 */
record LoadedColumn(int chunkX, int chunkZ) {
}
