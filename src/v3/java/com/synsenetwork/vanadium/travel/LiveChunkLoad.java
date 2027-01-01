package com.synsenetwork.vanadium.travel;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/** Chunks of a live level, kept by one ticket in their middle. */
public final class LiveChunkLoad implements ChunkLoad {
    /**
     * An object of its own, because vanilla tells tickets apart by that: taking this one back leaves those of other
     * journeys to the same place. It loads chunks and lets nothing in them tick, and isn't saved.
     */
    private final TicketType type = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);
    private final ServerChunkCache source;
    private final ChunkPos center;
    private final ChunkStatus status;
    private final List<ChunkPos> chunks;
    private final int ticketLevel;

    /** Null until vanilla has seen the ticket, which it does in the level's next tick at the latest. */
    private @Nullable CompletableFuture<Void> loading;
    private boolean closed;

    /**
     * @param radius in chunks around the center, in each direction
     * @param chunks those in this square that are needed. Without any nothing is loaded
     */
    public LiveChunkLoad(ServerChunkCache source, ChunkPos center, int radius, ChunkStatus status,
                         List<ChunkPos> chunks) {
        this.source = source;
        this.center = center;
        this.status = status;
        this.chunks = chunks;
        this.ticketLevel = ChunkLevel.byStatus(status) - radius;
        if (!chunks.isEmpty()) {
            source.addTicket(new Ticket(this.type, this.ticketLevel), center);
        }
    }

    @Override
    public Future.State state() {
        if (this.loading == null) {
            this.loading = this.request();
        }
        return this.loading == null ? Future.State.RUNNING : this.loading.state();
    }

    /** Asks vanilla for the chunks, without its managed wait, or returns null if they have no holders yet. */
    private @Nullable CompletableFuture<Void> request() {
        ChunkMap chunkMap = this.source.chunkMap;
        List<ChunkHolder> holders = new ArrayList<>(this.chunks.size());
        for (ChunkPos pos : this.chunks) {
            ChunkHolder holder = chunkMap.getUpdatingChunkIfPresent(pos.pack());
            if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(this.status)) {
                return null;
            }
            holders.add(holder);
        }

        List<CompletableFuture<ChunkResult<ChunkAccess>>> results = new ArrayList<>(holders.size());
        for (ChunkHolder holder : holders) {
            results.add(holder.scheduleChunkGenerationTask(this.status, chunkMap));
        }
        return CompletableFuture.allOf(results.toArray(CompletableFuture<?>[]::new)).thenRun(() -> {
            for (CompletableFuture<ChunkResult<ChunkAccess>> result : results) {
                if (!result.resultNow().isSuccess()) {
                    throw new IllegalStateException("a chunk near " + this.center + " can't be loaded: "
                            + result.resultNow().getError());
                }
            }
        });
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (!this.chunks.isEmpty()) {
            // Below the level of a full chunk the radius is negative.
            this.source.removeTicketWithRadius(this.type, this.center,
                    ChunkLevel.byStatus(FullChunkStatus.FULL) - this.ticketLevel);
        }
    }
}
