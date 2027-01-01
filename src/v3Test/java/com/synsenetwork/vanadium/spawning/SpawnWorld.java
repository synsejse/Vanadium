package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** What the tests of this package count: players in the middle of chunks, and mobs by chunk. */
final class SpawnWorld {
    private static final int CHUNK_SIZE = 16;

    private SpawnWorld() {
    }

    /** @param chunks x and z of each player's chunk, one after the other */
    static PlayerSpots playersIn(int... chunks) {
        UUID[] ids = new UUID[chunks.length / 2];
        double[] x = new double[ids.length];
        double[] z = new double[ids.length];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = new UUID(0, i);
            x[i] = chunks[2 * i] * CHUNK_SIZE + CHUNK_SIZE / 2.0;
            z[i] = chunks[2 * i + 1] * CHUNK_SIZE + CHUNK_SIZE / 2.0;
        }
        return new PlayerSpots(ids, x, z);
    }

    static SpawnMember mob(MobCategory category, int chunkX, int chunkZ) {
        return new SpawnMember(category, true, chunkX, chunkZ);
    }

    static void addPack(CountedMobs mobs, MobCategory category, int size, int chunkX, int chunkZ) {
        for (int i = 0; i < size; i++) {
            mobs.count(mob(category, chunkX, chunkZ));
        }
    }

    /** All that the request has, as a count of these chunks alone. */
    static PlayerCaps capsOf(CountRequest request) {
        Long2ObjectOpenHashMap<ColumnCount> columns = new Long2ObjectOpenHashMap<>();
        for (int i = 0; i < request.columns().length; i++) {
            ColumnCount count = request.counts()[i];
            if (count != null) {
                columns.put(request.columns()[i], count);
            }
        }
        PlayerCaps caps = new PlayerCaps(request.players());
        while (!caps.isComplete()) {
            caps.countNext(columns);
        }
        return caps;
    }

    /** Null if the request doesn't have the chunk, or has it without mobs. */
    static @Nullable ColumnCount columnOf(CountRequest request, int chunkX, int chunkZ) {
        for (int i = 0; i < request.columns().length; i++) {
            if (request.columns()[i] == ChunkPos.pack(chunkX, chunkZ)) {
                return request.counts()[i];
            }
        }
        return null;
    }
}
