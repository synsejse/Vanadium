package com.synsenetwork.vanadium.travel;

import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;

/**
 * What a {@link RespawnWait} needs from the levels. An interface so that tests need none. Nothing here waits for a
 * chunk. Server thread.
 *
 * @param <D> what decides where the player respawns. Two that are equal lead to the same place
 */
interface RespawnHost<D> {
    /** As it is set at this moment. */
    D destination();

    /** Loads the surroundings of the player's own respawn point. Without one there is nothing to load. */
    ChunkLoad loadSpawnPoint(D destination);

    /** Whether vanilla finds a place at the player's own respawn point, once that is loaded. Changes nothing. */
    boolean hasPlaceAtSpawnPoint(D destination);

    /** Loads what {@link #findWorldSpawn} reads at once. Often that is nothing. */
    ChunkLoad loadWorldSpawn(D destination);

    /** Begins vanilla's search for a place around the world's spawn. Cancelling it ends the search. */
    CompletableFuture<Vec3> findWorldSpawn(D destination);

    /** Loads the surroundings of a place that the search has found. */
    ChunkLoad loadArrival(D destination, Vec3 place);

    /** Whether a player still fits in there and has ground below, once its surroundings are loaded. */
    boolean isFree(D destination, Vec3 place);

    /**
     * Vanilla's last resort, in the column of blocks of a place whose surroundings are loaded: the first free place
     * from there upwards, and from that down to the ground. Null if nothing is free up to the top of the level.
     */
    @Nullable Vec3 findLastResort(D destination, Vec3 place);
}
