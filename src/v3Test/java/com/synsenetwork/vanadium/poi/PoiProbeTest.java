package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Probes on two workers. The test's thread is the host. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PoiProbeTest {
    private static final int WORKERS = 2;
    private static final int REACH = 1;

    private static final BlockPos START = new BlockPos(0, 0, 0);
    private static final BlockPos BED = new BlockPos(10, 0, 0);

    /** Further than one slice of a search gets, and in the third section from the start. */
    private static final BlockPos FAR_BED = new BlockPos(42, 0, 0);

    /** Of the walls around the villager or the bed, in blocks. */
    private static final int WALL_RADIUS = 3;

    private final PoiTerrain terrain = new PoiTerrain();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final Queue<PoiProbe> answers = new ConcurrentLinkedQueue<>();

    /** Of all probes. */
    private final AtomicInteger turns = new AtomicInteger();

    /** Lets a probe go that a test holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    @Test
    void heldProbeHoldsUpNoOther() {
        CountDownLatch held = new CountDownLatch(1);
        PoiProbe first = this.begin(BED, _ -> {
            held.countDown();
            Threads.await(this.release);
        });
        Threads.await(held);

        PoiProbe second = this.begin(BED, ProbeGate.OPEN);
        assertSame(second, this.awaitAnswer());
        assertNotNull(second.way());
        assertTrue(this.answers.isEmpty(), "the held probe has answered");

        this.release.countDown();
        assertSame(first, this.awaitAnswer());
        assertNotNull(first.way());
    }

    /** A test that holds a villager's probe relies on a way: an answer without one is no stale claim later. */
    @Test
    void gateHoldsNoProbeWithoutWay() {
        CountDownLatch held = new CountDownLatch(1);
        ProbeGate gate = _ -> {
            held.countDown();
            Threads.await(this.release);
        };
        this.terrain.putWalls(START, WALL_RADIUS, 2, PoiTerrain.STONE);
        PoiProbe enclosed = this.begin(BED, gate);
        assertSame(enclosed, this.awaitAnswer());
        assertNull(enclosed.way());
        assertEquals(1, held.getCount(), "the gate was called without a way");

        this.terrain.putWalls(START, WALL_RADIUS, 2, PoiTerrain.AIR);
        PoiProbe free = this.begin(BED, gate);
        Threads.await(held);
        assertTrue(this.answers.isEmpty(), "the held probe has answered");

        this.release.countDown();
        assertSame(free, this.awaitAnswer());
        assertLeadsTo(BED, free.way());
    }

    @Test
    void probeGoesOnWhenMissingTerrainIsThere() {
        this.terrain.setMissingFrom(1);
        PoiProbe probe = this.begin(FAR_BED, ProbeGate.OPEN);
        Threads.await(() -> this.terrain.waiting() != null, "the probe didn't ask for missing terrain");
        assertTrue(this.answers.isEmpty(), "the probe has answered without the terrain");

        this.terrain.setMissingFrom(Integer.MAX_VALUE);
        Objects.requireNonNull(this.terrain.waiting()).signal();
        assertSame(probe, this.awaitAnswer());
        assertLeadsTo(FAR_BED, probe.way());
    }

    @Test
    void longSearchTakesSeveralTurns() {
        PoiProbe probe = this.begin(FAR_BED, ProbeGate.OPEN);
        assertSame(probe, this.awaitAnswer());
        assertLeadsTo(FAR_BED, probe.way());
        assertTrue(this.turns.get() > 1, "one turn did the whole search");
    }

    @Test
    void wayLeadsThroughWoodenDoorsButNotThroughWalls() {
        this.terrain.putWalls(START, WALL_RADIUS, 2, PoiTerrain.STONE);
        this.begin(BED, ProbeGate.OPEN);
        assertNull(this.awaitAnswer().way());

        BlockPos door = START.east(WALL_RADIUS);
        this.terrain.put(door, PoiTerrain.WOODEN_DOOR);
        this.terrain.put(door.above(), PoiTerrain.WOODEN_DOOR);
        this.begin(BED, ProbeGate.OPEN);
        FoundWay way = this.awaitAnswer().way();
        assertLeadsTo(BED, way);
        assertTrue(contains(way, door), "the way doesn't lead through the door");
    }

    @Test
    void villagerJumpsOverBlocksButNotOverFences() {
        this.terrain.putWalls(START, WALL_RADIUS, 1, PoiTerrain.STONE);
        this.begin(BED, ProbeGate.OPEN);
        assertLeadsTo(BED, this.awaitAnswer().way());

        this.terrain.putWalls(START, WALL_RADIUS, 1, PoiTerrain.FENCE);
        this.begin(BED, ProbeGate.OPEN);
        assertNull(this.awaitAnswer().way());
    }

    /** The host's check before a claim, after the terrain or the villager's place has changed. */
    @Test
    void wayIsOnlyFollowedWhileItIsOpen() {
        this.begin(BED, ProbeGate.OPEN);
        FoundWay way = Objects.requireNonNull(this.awaitAnswer().way());
        assertTrue(this.canFollow(START, way));
        assertTrue(this.canFollow(BlockPos.of(way.places()[2]), way), "the villager can't go on in the middle");
        assertFalse(this.canFollow(START.north(WALL_RADIUS), way), "the villager is too far from the way");

        this.terrain.putWalls(BED, WALL_RADIUS, 2, PoiTerrain.STONE);
        assertFalse(this.canFollow(START, way), "the way leads through a wall");
        this.terrain.putWalls(BED, WALL_RADIUS, 2, PoiTerrain.AIR);
        assertTrue(this.canFollow(START, way));
    }

    private PoiProbe begin(BlockPos goal, ProbeGate gate) {
        Walker walker = PoiTerrain.villagerAt(START);
        WalkSearch search = new WalkSearch(PoiTerrain.steps(walker), walker, List.of(goal), REACH);
        PoiProbe probe = new PoiProbe(UUID.randomUUID(), search, _ -> {
            this.turns.incrementAndGet();
            return true;
        }, (_, owner) -> this.terrain.view(owner), this.publications.newPlan(), this.answers, gate);
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, probe));
        handle.signal();
        return probe;
    }

    private PoiProbe awaitAnswer() {
        Threads.await(() -> !this.answers.isEmpty() || this.failure.get() != null, "no probe has answered");
        assertNull(this.failure.get(), "a turn failed");
        return this.answers.remove();
    }

    private boolean canFollow(BlockPos from, FoundWay way) {
        WalkSteps steps = PoiTerrain.steps(PoiTerrain.villagerAt(from));
        steps.begin(this.terrain.view(null));
        try {
            return steps.follow(way.places()) != null;
        } finally {
            steps.end();
        }
    }

    private static void assertLeadsTo(BlockPos goal, @Nullable FoundWay way) {
        assertNotNull(way, "no way was found");
        assertEquals(0, way.goal());
        assertEquals(START, BlockPos.of(way.places()[0]));
        BlockPos end = BlockPos.of(way.places()[way.places().length - 1]);
        assertTrue(end.distManhattan(goal) <= REACH, () -> "the way ends at " + end);
    }

    private static boolean contains(FoundWay way, BlockPos pos) {
        for (long place : way.places()) {
            if (place == pos.asLong()) {
                return true;
            }
        }
        return false;
    }
}
