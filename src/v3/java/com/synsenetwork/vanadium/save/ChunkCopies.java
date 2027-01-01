package com.synsenetwork.vanadium.save;

import com.synsenetwork.vanadium.mixin.server.level.ServerChunkCacheInvoker;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A level's chunks and points of interest. Vanilla waits for each chunk that generation is still using. Here only the
 * flush does, and copies it as soon as it is let go.
 */
final class ChunkCopies implements FlushPart {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** For chunks that unload. Nothing else does that while {@code /save-off} holds. Chosen, not measured. */
    private static final long UNLOAD_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private final String name;
    private final ServerLevel level;
    private final ChunkMap chunks;
    private final ChunkSavesAccess saves;
    private final PointSavesAccess points;

    /** In use when they were last looked at. */
    private final Queue<ChunkHolder> waiting = new ArrayDeque<>();

    /** Chunks that this flush could not copy. They stay unsaved, so the next one tries them again. */
    private int failures;

    ChunkCopies(String name, ServerLevel level) {
        this.name = name;
        this.level = level;
        this.chunks = level.getChunkSource().chunkMap;
        this.saves = (ChunkSavesAccess) this.chunks;
        this.points = (PointSavesAccess) level.getPoiManager();
    }

    @Override
    public String name() {
        return this.name;
    }

    @Override
    public void begin() {
        // Otherwise a chunk that has just come back would be in neither of the two collections.
        ((ServerChunkCacheInvoker) this.level.getChunkSource()).vanadium$runDistanceManagerUpdates();

        this.saves.vanadium$restoreUnencoded();
        this.copyAll(this.saves.vanadium$visibleChunks());
        this.copyAll(this.saves.vanadium$unloadingChunks());

        this.points.vanadium$writeAll();
        long unloadEnd = System.nanoTime() + UNLOAD_NANOS;
        this.saves.vanadium$processUnloads(() -> System.nanoTime() - unloadEnd < 0);
    }

    private void copyAll(Collection<ChunkHolder> holders) {
        for (ChunkHolder holder : holders) {
            if (!this.tryCopy(holder)) {
                this.waiting.add(holder);
            }
        }
    }

    @Override
    public boolean copyRest(long deadlineNanos) {
        for (int left = this.waiting.size(); left > 0; left--) {
            ChunkHolder holder = this.waiting.remove();
            // One that has left the memory was copied then, or is counted as lost. Its place can have a newer chunk,
            // whose data an old one must not replace.
            if (this.saves.vanadium$isHeld(holder) && !this.tryCopy(holder)) {
                this.waiting.add(holder);
            }
            if (System.nanoTime() - deadlineNanos >= 0) {
                break;
            }
        }
        return this.waiting.isEmpty();
    }

    /** Returns false if the chunk is in use and has something to save, or may have once it is ready. */
    private boolean tryCopy(ChunkHolder holder) {
        ChunkAccess chunk = fullChunk(holder);
        boolean maySave = chunk == null ? holder.wasAccessibleSinceLastSave() : chunk.isUnsaved();
        if (!maySave) {
            return true;
        }
        if (!holder.isReadyForSaving()) {
            return false;
        }

        if (chunk != null && !this.copy(chunk)) {
            this.failures++;
            return true;
        }
        holder.refreshAccessibility();
        return true;
    }

    private boolean copy(ChunkAccess chunk) {
        try {
            return this.saves.vanadium$save(chunk);
        } catch (RuntimeException e) {
            LOGGER.error("Chunk {} of {} could not be copied", chunk.getPos(), this.level.dimension().identifier(), e);
            return false;
        }
    }

    /** As in vanilla, one that is still being generated isn't saved before it unloads. */
    private static @Nullable ChunkAccess fullChunk(ChunkHolder holder) {
        ChunkAccess chunk = holder.getLatestChunk();
        return chunk instanceof LevelChunk || chunk instanceof ImposterProtoChunk ? chunk : null;
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        CompletableFuture<Void> writes = CompletableFuture.allOf(this.chunks.synchronize(true),
                this.points.vanadium$files().synchronize(true));
        int uncopied = this.failures;
        int lost = this.saves.vanadium$takeLost();
        int incomplete = this.points.vanadium$incomplete().size();
        if (uncopied == 0 && lost == 0 && incomplete == 0) {
            return writes;
        }
        return writes.thenRun(() -> {
            throw new IllegalStateException(uncopied + " chunks could not be copied, the changes of " + lost
                    + " others were lost earlier, and the points of interest of " + incomplete
                    + " could not be encoded. Earlier messages have the reasons");
        });
    }
}
