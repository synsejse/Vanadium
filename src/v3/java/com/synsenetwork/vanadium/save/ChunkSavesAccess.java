package com.synsenetwork.vanadium.save;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;

import java.util.Collection;
import java.util.function.BooleanSupplier;

/** What {@link ChunkCopies} needs of a level's {@code ChunkMap}. Server thread. */
public interface ChunkSavesAccess {
    Collection<ChunkHolder> vanadium$visibleChunks();

    /** Out of the world, but still in memory. */
    Collection<ChunkHolder> vanadium$unloadingChunks();

    /** Whether the holder is still the one of its position. Another one may have taken its place since. */
    boolean vanadium$isHeld(ChunkHolder holder);

    /**
     * Minecraft's own: copies an unsaved chunk and has the copy encoded and written in the background.
     *
     * @return false if a full chunk could not be copied. It is unsaved again then
     */
    boolean vanadium$save(ChunkAccess chunk);

    /**
     * Marks the chunks as unsaved again whose newest copies could not be encoded. Reports one that has left the memory
     * by then, which only happens to the last changes of a chunk and while the server stops.
     */
    void vanadium$restoreUnencoded();

    /** How many chunks have left the memory without their changes since the last call. */
    int vanadium$takeLost();

    void vanadium$processUnloads(BooleanSupplier haveTime);
}
