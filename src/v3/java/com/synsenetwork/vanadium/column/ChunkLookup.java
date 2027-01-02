package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.mixin.world.level.chunk.LoadedLookupAccessor;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/**
 * What a chunk's holder has already. Nothing here asks for a chunk, runs a task or waits, and no answer is kept: one
 * that was missing is found as soon as it is there, and one that lost its tickets no longer. Server thread.
 */
public final class ChunkLookup {
    private ChunkLookup() {
    }

    /**
     * The chunk at this step, or null if it hasn't got there or its tickets don't reach that far. Below the full chunk
     * that can be an {@link ImposterProtoChunk}, as in vanilla.
     *
     * @param holder null where no chunk is wanted
     */
    public static @Nullable ChunkAccess find(@Nullable GenerationChunkHolder holder, ChunkStatus status) {
        if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(status)) {
            return null;
        }

        ChunkAccess chunk = holder.getChunkIfPresent(status);
        return chunk == null && status == ChunkStatus.FULL ? findInstalling(holder) : chunk;
    }

    /**
     * A chunk that the level has, while the callbacks of its load still run. Vanilla completes the full chunk's future
     * only after them, so a callback that waits for its own chunk would never get it. Null before
     * {@link LevelChunk#setLoaded}, and once the future is complete.
     *
     * @param holder null where no chunk is wanted
     */
    public static @Nullable LevelChunk findInstalling(@Nullable GenerationChunkHolder holder) {
        if (holder == null || holder.getChunkIfPresentUnchecked(ChunkStatus.FULL) != null) {
            return null;
        }

        // Vanilla puts the full chunk behind the earlier steps before it installs it. One from a file is there from the
        // first step on, long before the level has it.
        return holder.getChunkIfPresentUnchecked(ChunkStatus.FULL.getParent()) instanceof ImposterProtoChunk imposter
                && ((LoadedLookupAccessor) imposter.getWrapped()).vanadium$isLoaded() ? imposter.getWrapped() : null;
    }
}
