package com.synsenetwork.vanadium.travel;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;

/** The arena in a live level, kept by vanilla's own type of ticket. Server thread. */
final class LiveArenaHost implements ArenaHost {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** In chunks from the middle. Vanilla wants the entities there before it looks for the dragon or its crystals. */
    private static final int ENTITY_RADIUS = 1;

    private final ServerLevel level;
    private final List<ChunkPos> centers;

    LiveArenaHost(ServerLevel level, List<ChunkPos> centers) {
        this.level = level;
        this.centers = centers;
    }

    /** Vanilla holds and releases the ticket around chunk 0, 0, the first center. */
    @Override
    public void hold() {
        for (int i = 1; i < this.centers.size(); i++) {
            this.level.getChunkSource().addTicketWithRadius(TicketType.DRAGON, this.centers.get(i), DragonArena.RADIUS);
        }
    }

    @Override
    public void release() {
        for (int i = 1; i < this.centers.size(); i++) {
            this.level.getChunkSource().removeTicketWithRadius(
                    TicketType.DRAGON, this.centers.get(i), DragonArena.RADIUS);
        }
    }

    @Override
    public boolean isHeld() {
        for (ChunkPos center : this.centers) {
            ChunkHolder holder = this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(center.pack());
            if (holder == null
                    || holder.getTicketLevel() > ChunkLevel.byStatus(FullChunkStatus.FULL) - DragonArena.RADIUS) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean isLoaded(ChunkPos pos, int distance) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(pos.x(), pos.z());
        if (chunk == null) {
            return false;
        }
        // The ticket lets the outermost chunks load and nothing in them tick.
        if (distance < DragonArena.RADIUS && !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)) {
            return false;
        }
        return distance > ENTITY_RADIUS || this.level.areEntitiesLoaded(pos.pack());
    }

    @Override
    public void keepLevelTicking() {
        this.level.resetEmptyTime();
    }

    @Override
    public void loadCenters() {
        for (ChunkPos center : this.centers) {
            this.level.getChunk(center.x(), center.z());
        }
    }

    @Override
    public void reportMissing(ChunkPos chunk) {
        LOGGER.warn("The dragon fight in {} is still waiting for its arena. Chunk {} is not loaded. If this goes on, "
                + "look for errors about that chunk above", this.level.dimension().identifier(), chunk);
    }

    @Override
    public void reportUnfinished(RuntimeException failure) {
        LOGGER.error("The exit portal of the dragon fight in {} could not be opened before the server stopped. If the "
                + "dragon had just died, another one appears after the restart",
                this.level.dimension().identifier(), failure);
    }
}
