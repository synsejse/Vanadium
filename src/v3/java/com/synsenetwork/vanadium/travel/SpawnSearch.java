package com.synsenetwork.vanadium.travel;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * Owns the chunks of one of vanilla's searches for a place around a world's spawn. The search looks at one place after
 * the other, each in a callback that can come many ticks after the chunks did. They stay until the search has gone on
 * to the next place or has ended, by a find, a failure or a cancellation. So the callback never waits for a chunk.
 * Server thread.
 */
public final class SpawnSearch {
    /** In blocks along x and z. Vanilla's search for collisions reads so far around the block where a player stands. */
    private static final int REACH = 1;

    private final CompletableFuture<Vec3> search;

    /** Of the place that is looked at, or null before the first one and after the end. */
    private @Nullable CandidateLoad candidate;

    /** @param search vanilla's, which others can cancel */
    public SpawnSearch(CompletableFuture<Vec3> search) {
        this.search = search;
        search.whenComplete((place, _) -> this.end(place));
    }

    static ChunkPos chunkAt(int blockX, int blockZ) {
        return new ChunkPos(SectionPos.blockToSectionCoord(blockX), SectionPos.blockToSectionCoord(blockZ));
    }

    /** All chunks that vanilla reads for a place: one, or up to four at the edges of its chunk. */
    static List<ChunkPos> chunksAround(int blockX, int blockZ) {
        return ChunkPos.rangeClosed(chunkAt(blockX - REACH, blockZ - REACH), chunkAt(blockX + REACH, blockZ + REACH))
                .toList();
    }

    /**
     * Goes on to the next place and lets go of the one before. That comes last, as they often share chunks.
     *
     * @return what vanilla's callback has to wait for
     */
    public CompletableFuture<?> lookAt(CandidateLoad next) {
        CandidateLoad previous = this.candidate;
        this.candidate = next;
        if (previous != null) {
            previous.close();
        }
        return next.loaded();
    }

    /**
     * Vanilla's callback, unless the search has ended when its turn comes. The chunks are gone by then, and vanilla
     * would load them again while the server waits.
     */
    public BiConsumer<Object, Throwable> unlessEnded(BiConsumer<Object, Throwable> callback) {
        return (result, failure) -> {
            if (!this.search.isDone()) {
                callback.accept(result, failure);
            }
        };
    }

    private void end(@Nullable Vec3 place) {
        CandidateLoad last = this.candidate;
        this.candidate = null;
        if (last == null) {
            return;
        }
        if (place != null) {
            last.leaveForTick();
        }
        last.close();
    }
}
