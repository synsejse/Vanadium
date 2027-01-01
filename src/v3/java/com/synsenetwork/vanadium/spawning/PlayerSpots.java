package com.synsenetwork.vanadium.spawning;

import java.util.Arrays;
import java.util.UUID;

/**
 * Where the players of a level were at some moment, without the spectators, near whom nothing spawns. Immutable, as
 * long as nobody changes the arrays it was made of.
 */
final class PlayerSpots {
    /** Vanilla's {@code ChunkMap.playerIsCloseEnoughForSpawning}: to the middle of the chunk, in blocks. */
    private static final double SPAWN_DISTANCE = 128;

    private static final int CHUNK_SIZE = 16;

    /** A chunk further away than that along one axis is never near, in chunks. */
    static final int REACH = 8;

    private final UUID[] ids;
    private final double[] x;
    private final double[] z;

    /** @param x in blocks, as {@code z}, in the order of {@code ids} */
    PlayerSpots(UUID[] ids, double[] x, double[] z) {
        this.ids = ids;
        this.x = x;
        this.z = z;
    }

    int size() {
        return this.ids.length;
    }

    /** Returns -1 if the player isn't here. */
    int indexOf(UUID player) {
        return Arrays.asList(this.ids).indexOf(player);
    }

    /** Of the chunk that the player is in. */
    int chunkX(int player) {
        return (int) Math.floor(this.x[player] / CHUNK_SIZE);
    }

    int chunkZ(int player) {
        return (int) Math.floor(this.z[player] / CHUNK_SIZE);
    }

    /** Whether mobs in the chunk count for the player, and may spawn because of them. */
    boolean isNear(int player, int chunkX, int chunkZ) {
        double distanceX = chunkX * (double) CHUNK_SIZE + CHUNK_SIZE / 2.0 - this.x[player];
        double distanceZ = chunkZ * (double) CHUNK_SIZE + CHUNK_SIZE / 2.0 - this.z[player];
        return distanceX * distanceX + distanceZ * distanceZ < SPAWN_DISTANCE * SPAWN_DISTANCE;
    }

    /** Whether the same players stand at the same places. */
    boolean isSameAs(PlayerSpots other) {
        return Arrays.equals(this.ids, other.ids) && Arrays.equals(this.x, other.x) && Arrays.equals(this.z, other.z);
    }
}
