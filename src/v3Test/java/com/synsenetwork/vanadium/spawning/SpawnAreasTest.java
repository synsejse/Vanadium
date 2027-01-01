package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.spawning.SpawnAreas.Area;
import com.synsenetwork.vanadium.turn.TurnPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the chunks. Each area only has starts in its first chunk. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class SpawnAreasTest {
    private static final int WORKERS = 2;
    private static final int AREA_CHUNKS = 1 << SpawnAreas.CHUNK_SHIFT;
    private static final int AREA_BLOCKS = AREA_CHUNKS * 16;

    /** More than all areas of a test may have together. */
    private static final int MUCH_ROOM = 1000;

    /** The area that a test holds: the chunks from -8 to -1. */
    private static final int HELD = -1;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 1024, 1, (_, thrown) -> this.failure.set(thrown));
    private volatile PackTerrain terrain = PackTerrain.ground();
    private final PackFinder finder = new PackFinder(new Publications(WORKERS + 1, 8, 128), WORKERS,
            _ -> (x, y, z) -> this.terrain.section(x, y, z), PackTerrain.MATERIALS);
    private final SpawnAreas<String> areas = new SpawnAreas<>(this.finder, this.pool);

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.areas.close();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    /** Holds the scout of {@link #HELD} once it has searched, before the host can see what it found. */
    private void holdArea() {
        this.finder.setGate((areaX, _, _) -> {
            if (areaX == HELD) {
                this.held.countDown();
                Threads.await(this.release);
            }
        });
    }

    /** A start on the ground. */
    private void offer(int areaX, String chunk) {
        this.areas.offer(chunk, areaX * AREA_CHUNKS, 0, new SpawnStart(areaX * AREA_BLOCKS + 8, 0, 8, areaX));
    }

    private Area<String> awaitAnswer() {
        Threads.await(() -> this.failure.get() != null || this.areas.nextAnswer() != null, "no area has an answer");
        assertNull(this.failure.get(), "a turn failed");
        return Objects.requireNonNull(this.areas.nextAnswer());
    }

    /** Uses one permit as if a monster had been added, and returns the chunk of the start. */
    private String useAnswer() {
        Area<String> area = this.awaitAnswer();
        String chunk = area.chunkOf(Objects.requireNonNull(area.nextCluster(), "nothing was found on open ground"));
        assertNull(area.nextCluster());
        this.areas.usePermit(area);
        this.areas.finish(area);
        return chunk;
    }

    @Test
    void aHeldAreaDelaysNoOther() {
        this.holdArea();
        this.offer(HELD, "held");
        this.offer(1, "beside");
        this.areas.endTick(MUCH_ROOM);
        Threads.await(this.held);
        assertEquals("beside", this.useAnswer());

        // Nor one that only comes now. The held one still has its permits, and no second request.
        for (int round = 0; round < 3; round++) {
            this.offer(HELD, "too early");
            this.offer(2, "later");
            this.areas.endTick(MUCH_ROOM);
            assertEquals("later", this.useAnswer());
            assertEquals(SpawnAreas.MAX_PERMITS, this.areas.permits());
        }

        this.release.countDown();
        assertEquals("held", this.useAnswer());
        assertEquals(0, this.areas.permits());
        assertNull(this.areas.nextAnswer());
    }

    @Test
    void permitsNeverExceedTheRoom() {
        int room = 5;
        this.holdArea();
        this.offer(HELD, "held");
        this.offer(1, "one");
        this.areas.endTick(room);
        Threads.await(this.held);
        assertEquals(room, this.areas.permits());

        // Two went to the held area and three to the other, which adds one monster.
        this.useAnswer();
        assertEquals(2, this.areas.permits());
        this.offer(1, "one");
        this.offer(2, "two");
        this.offer(3, "three");
        this.areas.endTick(room - 1);
        assertEquals(room - 1, this.areas.permits());

        // The third got nothing, and its start is lost.
        assertEquals(Set.of("one", "two"), Set.of(this.useAnswer(), this.useAnswer()));
        assertEquals(2, this.areas.permits());
        this.areas.endTick(room - 1 - 2);
        assertNull(this.areas.nextAnswer());
    }

    /** As when other mobs have come while the permits were out. */
    @Test
    void thereAreNoNewPermitsWhileTheOldOnesTakeAllRoom() {
        this.holdArea();
        this.offer(HELD, "held");
        this.areas.endTick(4);
        Threads.await(this.held);

        this.offer(1, "one");
        this.areas.endTick(3);
        this.offer(1, "one");
        this.areas.endTick(-2);
        assertEquals(4, this.areas.permits());
        assertNull(this.areas.nextAnswer());
    }

    @Test
    void anAreaAddsNoMoreThanItHasPermitsFor() {
        this.offer(1, "one");
        this.areas.endTick(1);
        Area<String> area = this.awaitAnswer();
        assertTrue(area.hasPermit());
        this.areas.usePermit(area);
        assertFalse(area.hasPermit());
        assertThrows(IllegalStateException.class, () -> this.areas.usePermit(area));
    }

    /** As when all players have left, with its scout still held. Its late answer belongs to nobody. */
    @Test
    void aForgottenAreaGivesItsPermitsBackAndIsNotHeard() {
        this.holdArea();
        this.offer(HELD, "old");
        this.areas.endTick(MUCH_ROOM);
        Threads.await(this.held);
        for (int tick = 0; tick < SpawnAreas.MAX_IDLE_TICKS; tick++) {
            assertEquals(1, this.areas.size());
            this.areas.endTick(MUCH_ROOM);
        }
        assertEquals(0, this.areas.size());
        assertEquals(0, this.areas.permits());

        // The players are back, and the chunk was loaded again.
        this.offer(HELD, "new");
        this.areas.endTick(MUCH_ROOM);
        this.release.countDown();
        assertEquals("new", this.useAnswer());
        Threads.await(() -> this.pool.runningTurns().isEmpty() && this.pool.ownerCount() == 1,
                "the forgotten scout keeps its place");
        assertNull(this.areas.nextAnswer());
        assertEquals(0, this.areas.permits());
    }

    /** What was found stays as it was, with the chunk of that time, so that the host can see that it is stale. */
    @Test
    void anAnswerKeepsTheChunkThatItWasFoundIn() {
        // Equal ones would hide a chunk that was loaded again.
        String unloaded = new String("chunk");
        String loaded = new String("chunk");
        this.holdArea();
        this.offer(HELD, unloaded);
        this.areas.endTick(MUCH_ROOM);
        Threads.await(this.held);

        this.terrain = PackTerrain.of();
        this.offer(HELD, loaded);
        this.release.countDown();
        Area<String> area = this.awaitAnswer();
        assertSame(unloaded, area.chunkOf(Objects.requireNonNull(area.nextCluster())));
        this.areas.finish(area);

        this.offer(HELD, loaded);
        this.areas.endTick(MUCH_ROOM);
        assertNull(this.awaitAnswer().nextCluster(), "there is a site without ground");
    }

    @Test
    void anAreaWithoutTerrainWaitsBeforeItAsksForMore() {
        this.terrain = PackTerrain.groundWithout(AREA_CHUNKS);
        for (int i = 0; i < SpawnAreas.MAX_STARTS + 1; i++) {
            // In the middle of the missing section, so that each first step stays there.
            this.areas.offer("chunk", AREA_CHUNKS, 0, new SpawnStart(AREA_BLOCKS + 8, 0, 8, i));
        }
        this.areas.endTick(MUCH_ROOM);
        Area<String> area = this.awaitAnswer();
        for (SpawnCluster cluster = area.nextCluster(); cluster != null; cluster = area.nextCluster()) {
            assertTrue(cluster.start() < AreaScout.MAX_MISSING, "it went on without terrain");
        }
        this.areas.finish(area);

        this.terrain = PackTerrain.ground();
        for (int tick = 0; tick < SpawnAreas.RETRY_TICKS; tick++) {
            this.offer(1, "early");
            this.areas.endTick(MUCH_ROOM);
            assertEquals(0, this.areas.permits());
        }
        this.offer(1, "chunk");
        this.areas.endTick(MUCH_ROOM);
        assertEquals("chunk", this.useAnswer());
    }

    /** One chunk after the other, over several turns. */
    @Test
    void allStartsOfAnAreaAreSearched() {
        for (int i = 0; i < SpawnAreas.MAX_STARTS; i++) {
            int chunkX = i % AREA_CHUNKS;
            int chunkZ = i / AREA_CHUNKS;
            this.areas.offer("chunk " + i, chunkX, chunkZ, new SpawnStart(chunkX * 16, 0, chunkZ * 16, i));
        }
        this.areas.endTick(MUCH_ROOM);
        Area<String> area = this.awaitAnswer();
        for (int i = 0; i < SpawnAreas.MAX_STARTS; i++) {
            assertEquals("chunk " + i, area.chunkOf(Objects.requireNonNull(area.nextCluster())));
        }
        assertNull(area.nextCluster());
    }

    /** As when a level closes with an area on its way. */
    @Test
    void closingWaitsForNoScout() {
        this.holdArea();
        this.offer(HELD, "held");
        this.areas.endTick(MUCH_ROOM);
        Threads.await(this.held);

        this.areas.close();
        assertEquals(0, this.areas.size());
        assertEquals(0, this.areas.permits());
        assertNotNull(this.pool.runningTurns().getFirst(), "the scout is not held any more");
        this.release.countDown();
        Threads.await(() -> this.pool.ownerCount() == 0, "the scout keeps its place");
        assertNull(this.areas.nextAnswer());
    }
}
