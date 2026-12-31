package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.stage.ChunkTickAccess;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import static com.synsenetwork.vanadium.live.Checks.check;

/** The cached CHUNK positions against a fresh scan of the ticking chunks vanilla would visit. */
final class ChunkTickCacheChecks {
    private ChunkTickCacheChecks() {
    }

    /**
     * True once the cache built by this tick's chunk pass equals a fresh scan and holds the chunk. Ticket changes after
     * the pass can make them differ for a tick, so callers wait for agreement.
     */
    static boolean matchesWith(ServerLevel level, ChunkPos chunk) {
        LongSet cached = cachedPositions(level);
        return cached.equals(scannedPositions(level)) && cached.contains(chunk.pack());
    }

    /** As {@link #matchesWith}, but once the cache lacks the chunk. */
    static boolean matchesWithout(ServerLevel level, ChunkPos chunk) {
        LongSet cached = cachedPositions(level);
        return cached.equals(scannedPositions(level)) && !cached.contains(chunk.pack());
    }

    private static LongSet cachedPositions(ServerLevel level) {
        long[] cached = ((ChunkTickAccess) level.getChunkSource()).vanadium$chunkStage().cachedPositions();
        LongSet distinct = new LongOpenHashSet(cached);
        check(distinct.size() == cached.length, "the chunk tick cache holds a position twice");
        return distinct;
    }

    private static LongSet scannedPositions(ServerLevel level) {
        LongSet fresh = new LongOpenHashSet();
        level.getChunkSource().chunkMap.getDistanceManager().forEachEntityTickingChunk(fresh::add);
        return fresh;
    }
}
