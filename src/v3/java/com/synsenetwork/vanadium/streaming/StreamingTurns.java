package com.synsenetwork.vanadium.streaming;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Has workers encode the chunks that a level's players need, before vanilla sends them. Vanilla goes on deciding who
 * needs a chunk and how many a client can take, and sends the batches in order with everything else about the level.
 *
 * <p>A chunk that isn't ready stays among those that the player lacks. So no entity in it and no change of it is sent
 * ahead of it, a player who leaves never gets it, and the chunks behind it don't wait.
 *
 * <p>One per level, which closes it. Server thread.
 */
public final class StreamingTurns implements AutoCloseable {
    private final ServerLevel level;
    private final ChunkStreams streams;

    public StreamingTurns(VanadiumServer server, ServerLevel level) {
        this.level = level;
        this.streams = new ChunkStreams(server.turns());
    }

    /** The level's, or null before they start and after they have closed. */
    public static @Nullable StreamingTurns of(ServerLevel level) {
        WorldSimulation world = WorldSimulation.of(level);
        return world == null ? null : world.streaming();
    }

    /** For tests: every chunk that is copied from now on passes this gate. */
    public void setGate(StreamingGate gate) {
        this.streams.setGate(gate);
    }

    public StreamingProgress progress() {
        return this.streams.progress();
    }

    /** In each tick of the level, also while the game is frozen. */
    public void pump() {
        this.streams.pump();
    }

    /**
     * In place of vanilla's choice of a player's next batch. The caller sends the chunks at once.
     *
     * @param lacking the packed positions of all chunks that the player is yet to be sent. Loses those that are chosen
     * @param limit   how many the player may be sent, at least 1
     * @param around  the player's chunk
     * @return the nearest ones that are ready, the nearest first
     */
    public List<LevelChunk> collect(LongSet lacking, int limit, ChunkMap map, ChunkPos around) {
        long[] positions = lacking.toLongArray();
        // The distance, and below it the index of the position.
        long[] keys = new long[positions.length];
        for (int i = 0; i < positions.length; i++) {
            keys[i] = (long) around.distanceSquared(positions[i]) << Integer.SIZE | i;
        }
        // Most of a long backlog is for later batches, so it isn't sorted.
        LongHeapPriorityQueue nearest = new LongHeapPriorityQueue(keys);

        ChunkStreams.NextBatch batch = this.streams.nextBatch(limit);
        List<LevelChunk> chosen = new ArrayList<>();
        while (!nearest.isEmpty() && !batch.isFull()) {
            long position = positions[(int) nearest.dequeueLong()];
            LevelChunk chunk = map.getChunkToSend(position);
            if (chunk != null && batch.offer(this.stream(chunk))) {
                chosen.add(chunk);
                lacking.remove(position);
            }
        }
        return chosen;
    }

    private LevelChunkStream stream(LevelChunk chunk) {
        StreamingChunkAccess access = (StreamingChunkAccess) chunk;
        LevelChunkStream stream = access.vanadium$stream();
        if (stream == null) {
            stream = new LevelChunkStream(this.level, chunk);
            access.vanadium$setStream(stream);
        }
        return stream;
    }

    /** Ends all turns. Calling it again does nothing. */
    @Override
    public void close() {
        this.streams.close();
    }
}
