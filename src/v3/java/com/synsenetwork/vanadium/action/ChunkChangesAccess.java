package com.synsenetwork.vanadium.action;

/** A level's chunk source, which keeps the changed blocks that its players have still to hear of. Server thread. */
public interface ChunkChangesAccess {
    /** Sends those of a chunk now, as the level's tick does. Nothing if the chunk isn't loaded or has none. */
    void vanadium$sendChanges(int chunkX, int chunkZ);
}
