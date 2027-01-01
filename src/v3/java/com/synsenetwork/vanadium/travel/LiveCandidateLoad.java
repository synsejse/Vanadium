package com.synsenetwork.vanadium.travel;

import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * Chunks of a live level, each kept by a ticket of its own. Vanilla's ticket for a search runs out after a tick, and
 * the callback that looks at the place can come later than that. A {@link LiveChunkLoad} has to be asked each tick
 * whether it is done, and vanilla's search isn't ticked, so this one has vanilla's future.
 */
public final class LiveCandidateLoad implements CandidateLoad {
    /** In chunks. Nothing but the chunk with the ticket. */
    private static final int RADIUS = 0;

    /** An object of its own, because vanilla tells tickets apart by that. Other searches keep theirs. */
    private final TicketType type = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);
    private final ServerChunkCache source;
    private final ChunkPos center;
    private final List<ChunkPos> chunks;
    private final CompletableFuture<Void> loaded;

    /**
     * @param blockX  of the place
     * @param blockZ  of the place
     * @param vanilla adds a ticket of this type for a chunk, and returns vanilla's future of the chunk
     */
    public LiveCandidateLoad(ServerChunkCache source, int blockX, int blockZ,
                             BiFunction<TicketType, ChunkPos, CompletableFuture<?>> vanilla) {
        this.source = source;
        this.center = SpawnSearch.chunkAt(blockX, blockZ);
        this.chunks = SpawnSearch.chunksAround(blockX, blockZ);
        this.loaded = this.load(vanilla);
    }

    private CompletableFuture<Void> load(BiFunction<TicketType, ChunkPos, CompletableFuture<?>> vanilla) {
        List<CompletableFuture<?>> results = new ArrayList<>(this.chunks.size());
        try {
            for (ChunkPos chunk : this.chunks) {
                results.add(vanilla.apply(this.type, chunk));
            }
        } catch (RuntimeException e) {
            // Vanilla's search reports it, and its end lets go of the tickets that are there already.
            return CompletableFuture.failedFuture(e);
        }

        return CompletableFuture.allOf(results.toArray(CompletableFuture<?>[]::new)).thenRun(() -> {
            for (CompletableFuture<?> result : results) {
                // Vanilla's search doesn't look at this, and would load the chunk again while the server waits.
                if (result.resultNow() instanceof ChunkResult<?> chunk && !chunk.isSuccess()) {
                    throw new IllegalStateException("a chunk near " + this.center + " can't be loaded: "
                            + chunk.getError());
                }
            }
        });
    }

    @Override
    public CompletableFuture<?> loaded() {
        return this.loaded;
    }

    /** With vanilla's own ticket, which runs out by itself. */
    @Override
    public void leaveForTick() {
        this.source.addTicketWithRadius(TicketType.SPAWN_SEARCH, this.center, RADIUS);
    }

    /** Vanilla ignores it if there is no such ticket any more. */
    @Override
    public void close() {
        for (ChunkPos chunk : this.chunks) {
            this.source.removeTicketWithRadius(this.type, chunk, RADIUS);
        }
    }
}
