package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Whether all chunks are there that a dragon fight reads at once. Vanilla looks at one edge of its arena and then
 * waits for the rest, with the whole server. Here the fight waits alone until its ticket has loaded them, and so do
 * the crystals of a player who wants the dragon back, and the exit portal that opens when a dragon dies.
 *
 * <p>Belongs to one fight and isn't saved. Server thread.
 */
public final class DragonArena {
    /**
     * In chunks around the middle, and what vanilla's ticket loads. Vanilla looks for portals up to 8 chunks away. The
     * shape of one reaches up to 12 blocks from the block where it was found, so into the next chunk.
     */
    static final int RADIUS = EnderDragonFight.ARENA_TICKET_LEVEL;

    /** About a minute, as the fight asks once per tick. */
    static final int CHECKS_BEFORE_REPORT = 1200;

    /** @param distance in chunks from the middle, along the longer axis */
    private record Place(ChunkPos chunk, int distance) {
    }

    private final ArenaHost host;
    private final List<Place> places = new ArrayList<>();

    /** Of the place that was missing last. The others aren't asked while it is. */
    private int next;

    /** Whether all places were there, and the tickets have kept them since. */
    private boolean settled;

    /** How often in a row something was missing. */
    private int failedChecks;
    private boolean respawnRequested;

    /**
     * Opens the exit portal and does what belongs to it, after the dragon's death or an aborted respawn. Null unless
     * that waits for the arena.
     */
    private @Nullable Runnable ending;

    /** @param centers the middle chunks of the squares that the fight reads */
    DragonArena(ArenaHost host, List<ChunkPos> centers) {
        this.host = host;
        for (ChunkPos center : centers) {
            ChunkPos.rangeClosed(center, RADIUS).forEach(chunk ->
                    this.places.add(new Place(chunk, center.getChessboardDistance(chunk))));
        }
    }

    /**
     * Vanilla looks for an active portal around chunk 0, 0, where the gateways are, too, and for everything else around
     * the fight's origin.
     *
     * @param exitPortal where the level's file has the portal, or null if it isn't known. An edited file can have it
     *                   anywhere
     */
    public static DragonArena of(ServerLevel level, BlockPos origin, @Nullable BlockPos exitPortal) {
        Stream<BlockPos> middles = Stream.of(BlockPos.ZERO, origin);
        List<ChunkPos> centers = new ArrayList<>(middles.map(ChunkPos::containing).distinct().toList());
        if (exitPortal != null) {
            ChunkPos portal = ChunkPos.containing(exitPortal);
            // It reaches into the next chunk.
            if (centers.stream().noneMatch(center -> center.getChessboardDistance(portal) < RADIUS)) {
                centers.add(portal);
            }
        }
        return new DragonArena(new LiveArenaHost(level, centers), centers);
    }

    /**
     * When the server stops, before its levels are saved: does what still waits. This waits for the chunks, as no tick
     * follows. Vanilla's file can't say that a dragon has died without its portal, and would bring the dragon back.
     */
    public static void finishAll(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) {
            EnderDragonFight fight = level.getDragonFight();
            DragonArena arena = fight == null ? null : ((DragonArenaAccess) fight).vanadium$arena();
            if (arena != null) {
                arena.finishBeforeStop();
            }
        }
    }

    /** Each tick in which the fight needs its arena. */
    public void hold() {
        this.host.hold();
        if (this.ending != null) {
            this.host.keepLevelTicking();
        }
    }

    /** Each tick in which it doesn't. */
    public void release() {
        this.host.release();
        this.settled = false;
        this.next = 0;
        this.failedChecks = 0;
    }

    /** Whether the fight can read all of it without waiting. Cheap while something is missing and once all is there. */
    public boolean isReady() {
        if (this.settled && this.host.isHeld()) {
            return true;
        }

        int missing = this.firstMissing(this.next);
        if (missing == this.places.size() && this.next > 0) {
            // Those before it were there in an earlier tick, and can have gone.
            missing = this.firstMissing(0);
        }

        this.settled = missing == this.places.size();
        if (this.settled) {
            this.next = 0;
            this.failedChecks = 0;
            return true;
        }

        this.next = missing;
        this.failedChecks++;
        if (this.failedChecks == CHECKS_BEFORE_REPORT) {
            this.host.reportMissing(this.places.get(missing).chunk());
        }
        return false;
    }

    private int firstMissing(int from) {
        int index = from;
        while (index < this.places.size()
                && this.host.isLoaded(this.places.get(index).chunk(), this.places.get(index).distance())) {
            index++;
        }
        return index;
    }

    /** Somebody wants the dragon back, and the arena isn't ready. It is needed until then, also if nobody is near. */
    public void requestRespawn() {
        this.respawnRequested = true;
    }

    public boolean isRespawnRequested() {
        return this.respawnRequested;
    }

    /** Once the arena is ready. True if somebody has asked since the last time. */
    public boolean takeRespawnRequest() {
        boolean requested = this.respawnRequested;
        this.respawnRequested = false;
        return requested;
    }

    /**
     * Runs this at once if the arena is ready, and else from {@link #finishEnding} or when the server stops. The arena
     * is needed until then, also if nobody is near. While one waits, another is ignored: the portal opens once.
     *
     * @param ending vanilla's own handling, which looks again whether it still applies
     */
    public void end(Runnable ending) {
        if (this.ending != null) {
            return;
        }
        if (this.isReady()) {
            ending.run();
            return;
        }
        this.ending = ending;
        this.host.keepLevelTicking();
    }

    public boolean isEnding() {
        return this.ending != null;
    }

    /** Once the arena is ready. Does nothing if no ending waits. */
    public void finishEnding() {
        Runnable waiting = this.ending;
        if (waiting != null) {
            this.ending = null;
            waiting.run();
        }
    }

    /** A failure stays in here: if it got out, vanilla would stop without saving the world. */
    void finishBeforeStop() {
        if (this.ending == null) {
            return;
        }
        try {
            // Vanilla takes the height of a missing chunk for the bottom of the level. It loads what it builds in.
            this.host.loadCenters();
            this.finishEnding();
        } catch (RuntimeException e) {
            this.host.reportUnfinished(e);
        }
    }
}
