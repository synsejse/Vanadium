package com.synsenetwork.vanadium.terrain;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A chunk that nobody else needs, and the tickets that it is there for. They load it and nothing else: nothing in it
 * ticks, and they have no place in the save. No method waits. Server thread.
 */
final class RemoteChunk {
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** Of the tickets, as vanilla counts it from a full chunk. Negative, because the terrain's step comes before. */
    private static final int TERRAIN_RADIUS =
            ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(ChunkStatus.TERRAIN);
    private static final int FULL_RADIUS = 0;

    private final ServerChunkCache source;
    private final ChunkPos pos;

    /** The full chunk as it was last seen, or null if it hasn't been there since it was last asked for. */
    private @Nullable LevelChunk seen;
    private boolean unloaded;

    RemoteChunk(ServerLevel level, ChunkPos pos) {
        this.source = level.getChunkSource();
        this.pos = pos;
    }

    ChunkPos pos() {
        return this.pos;
    }

    /** The chunk stops after the terrain's step, before features of other chunks can change it. */
    void askForTerrain() {
        check(!this.isPresent(), () -> this + " is there already");
        this.source.addTicketWithRadius(TICKET, this.pos, TERRAIN_RADIUS);
    }

    void askForFull() {
        this.seen = null;
        this.unloaded = false;
        this.source.addTicketWithRadius(TICKET, this.pos, FULL_RADIUS);
    }

    /** Also if it has none. */
    void removeTickets() {
        this.source.removeTicketWithRadius(TICKET, this.pos, TERRAIN_RADIUS);
        this.source.removeTicketWithRadius(TICKET, this.pos, FULL_RADIUS);
    }

    /** Null as long as there is none. The first call after the ticket has taken effect asks vanilla to generate it. */
    @Nullable ChunkAccess terrain() {
        ChunkHolder holder = this.source.chunkMap.getUpdatingChunkIfPresent(this.pos.pack());
        if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(ChunkStatus.TERRAIN)) {
            return null;
        }

        return holder.scheduleChunkGenerationTask(ChunkStatus.TERRAIN, this.source.chunkMap)
                .getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null);
    }

    /** Null until the chunk is ready for the level, which takes some steps of its neighbours, too. */
    @Nullable LevelChunk full() {
        ChunkHolder holder = this.source.chunkMap.getUpdatingChunkIfPresent(this.pos.pack());
        LevelChunk chunk = holder == null ? null
                : holder.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).orElse(null);
        if (chunk != null) {
            this.seen = chunk;
        }
        return chunk;
    }

    /** For a step that comes after one that waited for it. */
    LevelChunk requireFull() {
        LevelChunk chunk = this.full();
        if (chunk == null) {
            throw new AssertionError(this + " is gone in spite of its ticket");
        }
        return chunk;
    }

    /** Hears of every chunk that the server unloads. */
    void noteUnload(LevelChunk chunk) {
        if (chunk == this.seen) {
            this.unloaded = true;
        }
    }

    /**
     * Whether the full chunk was given to the storage and let go. Until then vanilla can take the same object back,
     * and a later load would prove nothing about the save.
     */
    boolean isUnloaded() {
        return this.unloaded && !this.isPresent();
    }

    /** At any step. */
    boolean isPresent() {
        return this.source.chunkMap.getUpdatingChunkIfPresent(this.pos.pack()) != null;
    }

    @Override
    public String toString() {
        return "the chunk " + this.pos;
    }
}
