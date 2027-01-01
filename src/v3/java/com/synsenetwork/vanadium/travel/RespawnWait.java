package com.synsenetwork.vanadium.travel;

import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/**
 * Prepares one respawn: loads the player's own respawn point, and looks for a place around the world's spawn if there
 * is none at it. Each {@link #advance} checks again what was found before, because the world goes on meanwhile. It
 * changes nothing in the world. {@link PlayerRespawn} owns it. Server thread.
 *
 * @param <D> see {@link RespawnHost}
 */
final class RespawnWait<D> implements AutoCloseable {
    /**
     * So many searches around the world's spawn for one destination. If the last one's place isn't free either, the
     * player gets vanilla's last resort above or below it, so that who builds there can't keep a player dead. Chosen,
     * not measured.
     */
    static final int MAX_SEARCHES = 3;

    private final RespawnHost<D> host;

    /** What the rest was prepared for, or null before the first {@link #advance}. */
    private @Nullable D destination;
    private @Nullable ChunkLoad spawnPoint;

    /** Null as long as the player's own respawn point has had a place. */
    private @Nullable ChunkLoad worldSpawn;
    private @Nullable CompletableFuture<Vec3> search;
    private int searches;
    private @Nullable ChunkLoad arrival;

    /** Around the world's spawn, or null if none has been found or nothing is free there. */
    private @Nullable Vec3 place;

    /** What the last search found, if blocks fill everything above it, or else null. */
    private @Nullable Vec3 obstructedPlace;

    RespawnWait(RespawnHost<D> host) {
        this.host = host;
    }

    /**
     * Goes on as far as it can without waiting. On {@link Future.State#SUCCESS} vanilla can respawn the player without
     * waiting either, but only before anything else happens. A failure is final.
     */
    Future.State advance() {
        D current = this.host.destination();
        if (!current.equals(this.destination)) {
            this.close();
            this.destination = current;
            this.spawnPoint = this.host.loadSpawnPoint(current);
        }

        Future.State loaded = this.spawnPoint.state();
        if (loaded != Future.State.SUCCESS || this.host.hasPlaceAtSpawnPoint(current)) {
            return loaded;
        }
        return this.advanceWorldSpawn(current);
    }

    private Future.State advanceWorldSpawn(D current) {
        if (this.worldSpawn == null) {
            this.worldSpawn = this.host.loadWorldSpawn(current);
        }
        Future.State loaded = this.worldSpawn.state();
        if (loaded != Future.State.SUCCESS) {
            return loaded;
        }

        if (this.search == null) {
            this.search = this.host.findWorldSpawn(current);
            this.searches++;
        }
        Future.State searched = this.search.state();
        if (searched != Future.State.SUCCESS) {
            return searched;
        }

        Vec3 found = this.search.resultNow();
        this.place = found;
        if (this.arrival == null) {
            this.arrival = this.host.loadArrival(current, found);
        }
        Future.State arrived = this.arrival.state();
        if (arrived != Future.State.SUCCESS || this.host.isFree(current, found)) {
            return arrived;
        }
        if (this.searches < MAX_SEARCHES) {
            this.endSearch();
            return Future.State.RUNNING;
        }

        this.place = this.host.findLastResort(current, found);
        if (this.place == null) {
            this.obstructedPlace = found;
            return Future.State.FAILED;
        }
        return Future.State.SUCCESS;
    }

    /** The place around the world's spawn, or null if none has been found or looked for. */
    @Nullable Vec3 worldSpawnPlace() {
        return this.place;
    }

    /** What the last search found, if the respawn failed because nothing is free there any more, or else null. */
    @Nullable Vec3 obstructedPlace() {
        return this.obstructedPlace;
    }

    /** Why the search failed, or null if it didn't. */
    @Nullable Throwable searchFailure() {
        return this.search != null && this.search.state() == Future.State.FAILED ? this.search.exceptionNow() : null;
    }

    private void endSearch() {
        if (this.search != null) {
            this.search.cancel(false);
            this.search = null;
        }
        if (this.arrival != null) {
            this.arrival.close();
            this.arrival = null;
        }
        this.place = null;
        this.obstructedPlace = null;
    }

    /** Lets go of all chunks and ends the search. Calling it again does nothing. */
    @Override
    public void close() {
        this.endSearch();
        this.searches = 0;
        if (this.worldSpawn != null) {
            this.worldSpawn.close();
            this.worldSpawn = null;
        }
        if (this.spawnPoint != null) {
            this.spawnPoint.close();
            this.spawnPoint = null;
        }
        this.destination = null;
    }
}
