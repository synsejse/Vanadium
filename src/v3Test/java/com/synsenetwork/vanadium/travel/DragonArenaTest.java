package com.synsenetwork.vanadium.travel;

import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and a set has the chunks that are missing. */
final class DragonArenaTest {
    private static final int CHUNKS = (2 * DragonArena.RADIUS + 1) * (2 * DragonArena.RADIUS + 1);
    private static final ChunkPos FIRST = new ChunkPos(-DragonArena.RADIUS, -DragonArena.RADIUS);
    private static final ChunkPos LAST = new ChunkPos(DragonArena.RADIUS, DragonArena.RADIUS);

    private static final class Host implements ArenaHost {
        private final Set<ChunkPos> missing = new HashSet<>();
        private final List<ChunkPos> reported = new ArrayList<>();
        private boolean held;
        private int asked;
        private int keptTicking;
        private boolean centersLoaded;
        private @Nullable RuntimeException loadFailure;
        private @Nullable RuntimeException unfinished;

        @Override
        public void hold() {
            this.held = true;
        }

        @Override
        public void release() {
            this.held = false;
        }

        @Override
        public boolean isHeld() {
            return this.held;
        }

        @Override
        public boolean isLoaded(ChunkPos chunk, int distance) {
            this.asked++;
            return !this.missing.contains(chunk);
        }

        @Override
        public void reportMissing(ChunkPos chunk) {
            this.reported.add(chunk);
        }

        @Override
        public void keepLevelTicking() {
            this.keptTicking++;
        }

        @Override
        public void loadCenters() {
            if (this.loadFailure != null) {
                throw this.loadFailure;
            }
            this.centersLoaded = true;
        }

        @Override
        public void reportUnfinished(RuntimeException failure) {
            this.unfinished = failure;
        }

        private int takeAsked() {
            int taken = this.asked;
            this.asked = 0;
            return taken;
        }
    }

    private final Host host = new Host();
    private final DragonArena arena = new DragonArena(this.host, List.of(ChunkPos.ZERO));

    /** What has ended, in order. */
    private final List<String> endings = new ArrayList<>();

    private void checkNotReadyWithout(ChunkPos chunk) {
        DragonArena fresh = new DragonArena(this.host, List.of(ChunkPos.ZERO));
        fresh.hold();
        this.host.missing.add(chunk);
        assertFalse(fresh.isReady(), () -> "ready without " + chunk);
        this.host.missing.remove(chunk);
        assertTrue(fresh.isReady(), () -> "not ready with " + chunk);
    }

    @Test
    void eachChunkIsNeeded() {
        ChunkPos.rangeClosed(ChunkPos.ZERO, DragonArena.RADIUS).forEach(this::checkNotReadyWithout);
    }

    /** The edge that vanilla looks at, and the one that only the shape of a portal reaches. */
    @Test
    void oneLoadedEdgeIsNotTheArena() {
        ChunkPos.rangeClosed(ChunkPos.ZERO, DragonArena.RADIUS).filter(chunk -> chunk.z() != 8)
                .forEach(this.host.missing::add);
        this.arena.hold();
        assertFalse(this.arena.isReady());

        this.host.missing.removeIf(chunk -> ChunkPos.ZERO.getChessboardDistance(chunk) < DragonArena.RADIUS);
        assertFalse(this.arena.isReady());
        this.host.missing.clear();
        assertTrue(this.arena.isReady());
    }

    @Test
    void sparseChunksCanComeInAnyOrder() {
        List<ChunkPos> late = List.of(FIRST, new ChunkPos(-3, 7), ChunkPos.ZERO, new ChunkPos(8, -8), LAST);
        this.host.missing.addAll(late);
        this.arena.hold();
        for (ChunkPos chunk : late.reversed()) {
            assertFalse(this.arena.isReady());
            this.host.missing.remove(chunk);
        }
        assertTrue(this.arena.isReady());
    }

    @Test
    void onlyTheMissingChunkIsAskedFor() {
        this.host.missing.add(LAST);
        this.arena.hold();
        assertFalse(this.arena.isReady());
        assertEquals(CHUNKS, this.host.takeAsked());
        assertFalse(this.arena.isReady());
        assertEquals(1, this.host.takeAsked());
    }

    @Test
    void aSettledArenaIsNotAskedAgain() {
        this.arena.hold();
        assertTrue(this.arena.isReady());
        assertEquals(CHUNKS, this.host.takeAsked());
        assertTrue(this.arena.isReady());
        assertEquals(0, this.host.takeAsked());
    }

    @Test
    void aChunkThatGoesWhileAnotherIsAwaitedIsMissed() {
        this.host.missing.add(LAST);
        this.arena.hold();
        assertFalse(this.arena.isReady());

        this.host.missing.add(FIRST);
        this.host.missing.remove(LAST);
        assertFalse(this.arena.isReady());
        this.host.missing.remove(FIRST);
        assertTrue(this.arena.isReady());
    }

    @Test
    void anArenaWithoutItsTicketIsCheckedEachTime() {
        assertTrue(this.arena.isReady());
        this.host.missing.add(ChunkPos.ZERO);
        assertFalse(this.arena.isReady());
    }

    @Test
    void aReleasedArenaIsCheckedAgain() {
        this.arena.hold();
        assertTrue(this.arena.isReady());
        this.arena.release();
        this.host.missing.add(ChunkPos.ZERO);
        this.arena.hold();
        assertFalse(this.arena.isReady());
    }

    /** One that overlaps with the first, and one far away with negative coordinates. */
    @Test
    void bothSquaresAreNeeded() {
        for (ChunkPos origin : List.of(new ChunkPos(3, -2), new ChunkPos(-400, 700))) {
            DragonArena both = new DragonArena(this.host, List.of(ChunkPos.ZERO, origin));
            ChunkPos corner = new ChunkPos(origin.x() + DragonArena.RADIUS, origin.z() - DragonArena.RADIUS);
            both.hold();
            this.host.missing.add(corner);
            assertFalse(both.isReady());
            this.host.missing.remove(corner);
            this.host.missing.add(FIRST);
            assertFalse(both.isReady());
            this.host.missing.remove(FIRST);
            assertTrue(both.isReady());
        }
    }

    @Test
    void aLongWaitIsReportedOnce() {
        this.host.missing.add(LAST);
        this.arena.hold();
        for (int i = 1; i < DragonArena.CHECKS_BEFORE_REPORT; i++) {
            assertFalse(this.arena.isReady());
        }
        assertEquals(List.of(), this.host.reported);
        assertFalse(this.arena.isReady());
        assertFalse(this.arena.isReady());
        assertEquals(List.of(LAST), this.host.reported);
    }

    @Test
    void aRespawnIsKeptUntilItIsTaken() {
        assertFalse(this.arena.takeRespawnRequest());
        this.arena.requestRespawn();
        this.arena.requestRespawn();
        this.arena.release();
        assertTrue(this.arena.isRespawnRequested());
        assertTrue(this.arena.takeRespawnRequest());
        assertFalse(this.arena.isRespawnRequested());
        assertFalse(this.arena.takeRespawnRequest());
    }

    @Test
    void aFightInAReadyArenaEndsAtOnce() {
        this.arena.hold();
        this.arena.end(() -> this.endings.add("death"));
        assertEquals(List.of("death"), this.endings);
        assertFalse(this.arena.isEnding());
        assertEquals(0, this.host.keptTicking);

        this.arena.finishEnding();
        assertEquals(List.of("death"), this.endings);
    }

    /** Nobody is near: the fight has no arena when the dragon dies, and lets go of it once more before it is ready. */
    @Test
    void anEndingIsKeptUntilTheArenaIsBack() {
        this.host.missing.add(ChunkPos.ZERO);
        this.arena.end(() -> this.endings.add("death"));
        assertTrue(this.arena.isEnding());
        assertEquals(1, this.host.keptTicking);

        this.arena.hold();
        assertEquals(2, this.host.keptTicking);
        assertFalse(this.arena.isReady());
        this.arena.release();
        this.arena.hold();
        assertFalse(this.arena.isReady());
        assertEquals(List.of(), this.endings);

        this.host.missing.clear();
        assertTrue(this.arena.isReady());
        this.arena.finishEnding();
        assertEquals(List.of("death"), this.endings);
        assertFalse(this.arena.isEnding());

        int keptTicking = this.host.keptTicking;
        this.arena.hold();
        assertEquals(keptTicking, this.host.keptTicking);
    }

    /** The second one comes when the chunks are there, but before the tick that finishes the first. */
    @Test
    void thePortalOpensOnce() {
        this.host.missing.add(LAST);
        this.arena.end(() -> this.endings.add("first"));
        this.host.missing.clear();
        this.arena.end(() -> this.endings.add("second"));
        assertEquals(List.of(), this.endings);

        this.arena.finishEnding();
        this.arena.finishEnding();
        assertEquals(List.of("first"), this.endings);
    }

    @Test
    void aStoppingServerLoadsOnlyForAnEnding() {
        this.arena.finishBeforeStop();
        assertFalse(this.host.centersLoaded);

        this.host.missing.add(ChunkPos.ZERO);
        this.arena.end(() -> {
            assertTrue(this.host.centersLoaded, "the height is read before the chunk is there");
            this.endings.add("death");
        });
        this.arena.finishBeforeStop();
        this.arena.finishBeforeStop();
        assertEquals(List.of("death"), this.endings);
        assertNull(this.host.unfinished);
    }

    @Test
    void aFailedLoadDoesNotKeepTheServerFromSaving() {
        this.host.missing.add(ChunkPos.ZERO);
        this.host.loadFailure = new IllegalStateException("no chunk");
        this.arena.end(() -> this.endings.add("death"));
        this.arena.finishBeforeStop();
        assertSame(this.host.loadFailure, this.host.unfinished);
        assertEquals(List.of(), this.endings);
    }
}
