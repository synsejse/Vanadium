package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.FutureTask;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A loaded chunk is found by any thread without a lock, with Vanadium on and off, and no longer than it is loaded. */
final class ChunkLookupChecks {
    private static final int READERS = 4;
    private static final Duration READING_LIMIT = Duration.ofSeconds(10);

    /** Nothing else goes there. */
    private static final ChunkPos UNLOADED = new ChunkPos(-70, 90);

    private static final Field PLAYER_TICKETS = Reflection.field(DistanceManager.class, "playerTicketManager");
    private static final Field LAST_POS = Reflection.field(ServerChunkCache.class, "lastChunkPos");
    private static final Field LAST_STATUS = Reflection.field(ServerChunkCache.class, "lastChunkStatus");
    private static final Field LAST_CHUNK = Reflection.field(ServerChunkCache.class, "lastChunk");

    private final ServerLevel level;
    private final ServerChunkCache source;

    ChunkLookupChecks(ServerLevel level) {
        this.level = level;
        this.source = level.getChunkSource();
    }

    void run() {
        this.checkLongSimulationDistance();
        check(this.source instanceof ParallelChunkCache, "parallel chunk cache was not installed");
        // Untracked positions distinguish setLoaded publication from vanilla holder lookup.
        LevelChunk first = new LevelChunk(this.level, new ChunkPos(-100000, -1));
        List<LevelChunk> chunks = List.of(first, new LevelChunk(this.level, new ChunkPos(-1, -100000)),
                new LevelChunk(this.level, new ChunkPos(100000, 0)));
        LevelChunk replacement = new LevelChunk(this.level, first.getPos());
        VanadiumConfig config = Vanadium.config();
        boolean enabled = config.enabled;
        try {
            for (LevelChunk chunk : chunks) {
                chunk.setLoaded(true);
            }
            config.enabled = true;
            this.checkLoaded(chunks);
            config.enabled = false;
            this.checkLoaded(chunks);

            replacement.setLoaded(true);
            first.setLoaded(false);
            check(this.source.getChunkNow(first.getPos().x(), first.getPos().z()) == replacement,
                    "old unload removed the replacement");
            replacement.setLoaded(false);
            for (LevelChunk chunk : chunks) {
                chunk.setLoaded(false);
            }
            for (LevelChunk chunk : chunks) {
                this.checkUnloaded(chunk.getPos());
            }

            // Exercise real misses/loads and publication, with Vanadium still disabled.
            for (int x = -8; x >= -9; x--) {
                LevelChunk chunk = this.level.getChunk(x, -8);
                check(this.source.getChunkNow(chunk.getPos().x(), chunk.getPos().z()) == chunk,
                        "loaded chunk was not published");
            }
            this.checkMissingOnAnotherThread();
            this.checkVanillaCacheIsEmpty();
            System.out.println("CHUNK_LOOKUP_CHECKS_PASSED enabled=on/off");
        } finally {
            for (LevelChunk chunk : chunks) {
                chunk.setLoaded(false);
            }
            replacement.setLoaded(false);
            config.enabled = enabled;
        }
    }

    private void checkLoaded(List<LevelChunk> chunks) {
        Threads.runTogether(READERS, READING_LIMIT, _ -> {
            for (int i = 0; i < 100; i++) {
                for (LevelChunk chunk : chunks) {
                    ChunkPos pos = chunk.getPos();
                    check(this.source.getChunkNow(pos.x(), pos.z()) == chunk, "loaded lookup missed");
                    check(this.source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == chunk,
                            "FULL lookup missed");
                    check(this.source.hasChunk(pos.x(), pos.z()), "loaded chunk reported absent");
                }
            }
        });

        // A loaded full chunk satisfies every lower ChunkStatus lock-free (matching vanilla FULL >= status).
        ChunkPos pos = chunks.getFirst().getPos();
        for (ChunkStatus status : List.of(ChunkStatus.STRUCTURE_STARTS, ChunkStatus.STRUCTURE_REFERENCES,
                ChunkStatus.BIOMES)) {
            ChunkAccess found = this.source.getChunk(pos.x(), pos.z(), status, false);
            check(found == chunks.getFirst(), "FULL chunk missed " + status + " lookup");
        }
    }

    private void checkUnloaded(ChunkPos pos) {
        check(this.source.getChunkNow(pos.x(), pos.z()) == null, "unloaded chunk retained");
        check(!this.source.hasChunk(pos.x(), pos.z()), "untracked chunk reported present");
        check(this.source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null,
                "missing lookup returned a chunk");
    }

    /**
     * A thread of a mod's leaves a missing chunk to the server thread and waits for it, as in vanilla: until the server
     * thread gets to that, nothing has asked for the chunk.
     */
    private void checkMissingOnAnotherThread() {
        FutureTask<ChunkAccess> answer = new FutureTask<>(
                () -> this.source.getChunk(UNLOADED.x(), UNLOADED.z(), ChunkStatus.FULL, true));
        Thread reader = Thread.ofPlatform().daemon().name("ChunkLookupChecks-Reader").start(answer);
        long deadline = System.nanoTime() + READING_LIMIT.toNanos();
        while (reader.getState() != Thread.State.WAITING) {
            check(System.nanoTime() < deadline, "another thread did not wait for the server thread to load a chunk");
            Thread.onSpinWait();
        }
        check(this.source.getVisibleChunkIfPresent(UNLOADED.pack()) == null, "another thread asked for a chunk itself");

        Fixtures.awaitChunks(this.level, answer::isDone, () -> "another thread got no chunk");
        check(answer.resultNow() == this.source.getChunkNow(UNLOADED.x(), UNLOADED.z()),
                "another thread did not get the loaded chunk");
    }

    /**
     * Vanilla's four-entry cache must remain empty (immutable after {@code <init>}) so {@code super.getChunk} never
     * races it.
     */
    private void checkVanillaCacheIsEmpty() {
        for (long pos : Reflection.<long[]>get(LAST_POS, this.source)) {
            check(pos == ChunkPos.INVALID_CHUNK_POS, "four-entry cache recorded a chunk position");
        }
        for (Object status : Reflection.<Object[]>get(LAST_STATUS, this.source)) {
            check(status == null, "four-entry cache recorded a chunk status");
        }
        for (Object chunk : Reflection.<Object[]>get(LAST_CHUNK, this.source)) {
            check(chunk == null, "four-entry cache retained a chunk");
        }
    }

    /** {@code server.properties} may have any simulation distance; C2ME follows players no further than 32 chunks. */
    private void checkLongSimulationDistance() {
        Object tickets = Reflection.get(PLAYER_TICKETS, this.source.chunkMap.getDistanceManager());
        Field followed = Reflection.field(tickets.getClass(), "viewDistance");
        int usual = Reflection.get(followed, tickets);
        this.source.setSimulationDistance(40);
        int far = Reflection.get(followed, tickets);
        check(far == 32, "players are followed for " + far + " chunks");
        this.source.setSimulationDistance(usual);
        check(Reflection.<Integer>get(followed, tickets) == usual, "the simulation distance could not be set back");
    }
}
