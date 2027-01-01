package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.CompletableFuture;

/**
 * A level's entities. Those of a chunk can't be written before the chunk's saved ones are read, which would be lost.
 * Vanilla reads them while everybody waits, and waits forever if it can't. Here only the flush waits, and it fails.
 */
final class EntityCopies implements FlushPart {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final String name;
    private final EntitySavesAccess saves;

    /** Packed positions of the chunks that aren't copied yet. The one that was tried last is at the end. */
    private final LongArrayFIFOQueue waiting = new LongArrayFIFOQueue();

    /** Chunks whose entities could not be copied. */
    private int failures;

    EntityCopies(String name, ServerLevel level) {
        this(name, ((LevelEntitiesAccess) level).vanadium$entitySaves());
    }

    /** Only tests have other saves than a level's. */
    EntityCopies(String name, EntitySavesAccess saves) {
        this.name = name;
        this.saves = saves;
    }

    @Override
    public String name() {
        return this.name;
    }

    @Override
    public void begin() {
        this.saves.vanadium$admitLoaded(System.nanoTime());
        for (LongIterator chunks = this.saves.vanadium$chunksToSave().iterator(); chunks.hasNext();) {
            long chunk = chunks.nextLong();
            if (!this.tryCopy(chunk)) {
                this.waiting.enqueue(chunk);
            }
        }
    }

    @Override
    public boolean copyRest(long deadlineNanos) {
        if (this.waiting.isEmpty()) {
            return true;
        }

        this.saves.vanadium$admitLoaded(deadlineNanos);
        for (int left = this.waiting.size(); left > 0; left--) {
            long chunk = this.waiting.dequeueLong();
            if (!this.tryCopy(chunk)) {
                this.waiting.enqueue(chunk);
            }
            // Also after one that still waits: there can be thousands, and the next call goes on behind it.
            if (System.nanoTime() - deadlineNanos >= 0) {
                break;
            }
        }
        return this.waiting.isEmpty();
    }

    /** Returns false if the chunk's saved entities aren't read yet. */
    private boolean tryCopy(long chunk) {
        try {
            if (this.saves.vanadium$save(chunk)) {
                return true;
            }
        } catch (RuntimeException e) {
            LOGGER.error("The entities of chunk {} could not be copied for {}", ChunkPos.unpack(chunk), this.name, e);
            this.failures++;
            return true;
        }

        if (this.saves.vanadium$isUnreadable(chunk)) {
            LOGGER.error("The entities in chunk {} were not saved for {}, because those in its file can't be read and "
                    + "would be lost", ChunkPos.unpack(chunk), this.name);
            this.failures++;
            return true;
        }
        return false;
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        CompletableFuture<Void> writes = this.saves.vanadium$files().synchronize(true);
        int failed = this.failures;
        if (failed == 0) {
            return writes;
        }
        return writes.thenRun(() -> {
            throw new IllegalStateException("The entities of " + failed
                    + " chunks could not be copied. Earlier messages have the reasons");
        });
    }
}
