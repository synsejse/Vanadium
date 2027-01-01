package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.atomic.LongAdder;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * How far the server let one {@link Explorer} get during the measured time, and how long the player waited for
 * terrain. Each has its own, so that a fast one can't hide another that stands still. Server thread, except for
 * {@link #noteGenerated}.
 */
final class ExplorerProgress {
    private static final long NO_WAIT = -1;

    private final ExplorerRoute route;

    /** Along the route, since the start of the server. */
    private final LongAdder newChunks = new LongAdder();
    private long newChunksBefore;
    private long measuredChunks;

    /** In blocks along the route, as the server has the player. */
    private double startDistance;
    private double distance;
    private int ticks;
    private int playableTicks;

    /** Since when the terrain ahead is missing, in nanoseconds after {@link #beginNanos}, or {@link #NO_WAIT}. */
    private long waitStart = NO_WAIT;
    private long beginNanos;
    private final Distribution waits = new Distribution();

    ExplorerProgress(ExplorerRoute route) {
        this.route = route;
    }

    ExplorerRoute route() {
        return this.route;
    }

    /** A chunk of the Nether is new. Any thread. */
    void noteGenerated(ChunkPos chunk) {
        if (this.route.covers(chunk)) {
            this.newChunks.increment();
        }
    }

    void begin(Vec3 position, long now) {
        this.newChunksBefore = this.newChunks.sum();
        this.startDistance = this.route.distance(position);
        this.distance = this.startDistance;
        this.beginNanos = now;
    }

    /**
     * At the end of a measured tick.
     *
     * @param terrainAhead whether the player may fly on
     * @param playable     whether entities tick where the player is
     */
    void endTick(Vec3 position, boolean terrainAhead, boolean playable, long now) {
        this.distance = this.route.distance(position);
        this.ticks++;
        this.playableTicks += playable ? 1 : 0;
        if (terrainAhead) {
            this.endWait(now);
        } else if (this.waitStart == NO_WAIT) {
            this.waitStart = now - this.beginNanos;
        }
    }

    private void endWait(long now) {
        if (this.waitStart != NO_WAIT) {
            this.waits.add(now - this.beginNanos - this.waitStart);
            this.waitStart = NO_WAIT;
        }
    }

    /** A wait that isn't over counts as long as it was. */
    void end(long now) {
        this.endWait(now);
        this.measuredChunks = this.newChunks.sum() - this.newChunksBefore;
    }

    /** What the server moved the player along the route, in blocks. */
    double blocksAccepted() {
        return this.distance - this.startDistance;
    }

    /** Adds to what the client counted. */
    void report(JsonObject json) {
        json.addProperty("name", this.route.name());
        json.addProperty("heading", this.route.heading().getSerializedName());
        json.addProperty("blocksAccepted", Math.round(this.blocksAccepted() * 10) / 10.0);
        json.addProperty("newChunks", this.measuredChunks);
        json.addProperty("ticks", this.ticks);
        json.addProperty("ticksInPlayableTerrain", this.playableTicks);
        json.add("waitForTerrain", this.waits.millis());
    }

    void checkWorked() {
        check(this.blocksAccepted() > 0, () -> this.route.name() + " got nowhere");
        check(this.measuredChunks > 0, () -> "no terrain was generated for " + this.route.name());
    }
}
