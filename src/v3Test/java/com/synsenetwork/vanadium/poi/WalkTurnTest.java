package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Searches for walks on two workers. The test's thread is the host. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class WalkTurnTest {
    private static final int WORKERS = 2;

    private static final BlockPos START = new BlockPos(0, 0, 0);
    private static final BlockPos GOAL = new BlockPos(10, 0, 0);

    /** Of the walls around the villager, in blocks. */
    private static final int WALL_RADIUS = 3;

    private record Begun(WalkTurn turn, TurnHandle handle) {
    }

    private final PoiTerrain terrain = new PoiTerrain();
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));

    /** Of all searches, also those that do nothing because of {@link #frozen}. */
    private final AtomicInteger turns = new AtomicInteger();
    private volatile boolean frozen;

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get(), "a turn failed");
    }

    @Test
    void heldSearchHoldsUpNoOther() {
        Begun first = this.begin(this::hold);
        Threads.await(this.held);

        Begun second = this.begin(ProbeGate.OPEN);
        this.awaitAnswer(second);
        assertEndsAt(GOAL, second.turn.way());
        assertFalse(first.turn.isAnswered(), "the held search has answered");

        this.release.countDown();
        this.awaitAnswer(first);
        assertEndsAt(GOAL, first.turn.way());
    }

    /** As when the villager dies or wants to go elsewhere while its search is held. */
    @Test
    void retiredSearchGetsNoMoreTurns() {
        Begun search = this.begin(this::hold);
        Threads.await(this.held);
        search.handle.retire();
        assertFalse(search.handle.signal(), "a retired search takes signals");

        Begun next = this.begin(ProbeGate.OPEN);
        this.awaitAnswer(next);
        this.release.countDown();
        Threads.await(() -> this.pool.runningTurns().isEmpty(), "the retired search still runs");
        assertFalse(search.handle.signal(), "the retired search has come back");
    }

    @Test
    void frozenSearchGoesOnWithTheTurns() {
        this.frozen = true;
        Begun search = this.begin(ProbeGate.OPEN);
        Threads.await(() -> this.turns.get() == 1, "the search had no turn");
        Threads.await(() -> this.pool.runningTurns().isEmpty(), "the frozen turn doesn't end");
        assertEquals(1, this.turns.get(), "a frozen search asked for another turn");
        assertFalse(search.turn.isAnswered(), "a frozen search has answered");

        this.frozen = false;
        this.pool.signalAll();
        this.awaitAnswer(search);
        assertTrue(search.turn.reachesGoal());
    }

    @Test
    void wayToUnreachableGoalEndsNearIt() {
        this.terrain.putWalls(START, WALL_RADIUS, 2, PoiTerrain.STONE);
        Begun search = this.begin(ProbeGate.OPEN);
        this.awaitAnswer(search);
        assertFalse(search.turn.reachesGoal(), "the way leads through a wall");
        assertEndsAt(START.east(WALL_RADIUS - 1), search.turn.way());
    }

    /** A navigation cuts corners by the types of the places, but not at a door. */
    @Test
    void followedWayBeginsAtTheVillagerAndKnowsItsDoors() {
        this.terrain.putWalls(START, WALL_RADIUS, 2, PoiTerrain.STONE);
        BlockPos door = START.east(WALL_RADIUS);
        this.terrain.put(door, PoiTerrain.WOODEN_DOOR);
        this.terrain.put(door.above(), PoiTerrain.WOODEN_DOOR);
        Begun search = this.begin(ProbeGate.OPEN);
        this.awaitAnswer(search);

        // In the middle of the way, which is straight.
        BlockPos from = START.east();
        List<Node> followed = this.follow(from, search.turn.way());
        assertNotNull(followed, "the villager can't follow its way");
        assertEquals(from, followed.getFirst().asBlockPos());
        assertEquals(GOAL, followed.getLast().asBlockPos());
        Node atDoor = followed.stream().filter(node -> node.asBlockPos().equals(door)).findAny().orElseThrow();
        assertEquals(PathType.WALKABLE_DOOR, atDoor.type);

        this.terrain.put(door, PoiTerrain.STONE);
        assertNull(this.follow(from, search.turn.way()), "the way leads through a door that is gone");
    }

    private void hold(UUID villager) {
        this.held.countDown();
        Threads.await(this.release);
    }

    private Begun begin(ProbeGate gate) {
        Walker walker = PoiTerrain.villagerAt(START);
        WalkSearch search = new WalkSearch(PoiTerrain.steps(walker), walker, List.of(GOAL), 0);
        WalkTurn turn = new WalkTurn(UUID.randomUUID(), search, _ -> {
            this.turns.incrementAndGet();
            return !this.frozen;
        }, (_, owner) -> this.terrain.view(owner), this.publications.newPlan(), gate);
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, turn));
        handle.signal();
        return new Begun(turn, handle);
    }

    private void awaitAnswer(Begun search) {
        Threads.await(() -> search.turn.isAnswered() || this.failure.get() != null, "the search has not answered");
        assertNull(this.failure.get(), "a turn failed");
    }

    private @Nullable List<Node> follow(BlockPos from, FoundWay way) {
        WalkSteps steps = PoiTerrain.steps(PoiTerrain.villagerAt(from));
        steps.begin(this.terrain.view(null));
        try {
            return steps.follow(way.places());
        } finally {
            steps.end();
        }
    }

    private static void assertEndsAt(BlockPos end, FoundWay way) {
        assertEquals(START, BlockPos.of(way.places()[0]));
        assertEquals(end, BlockPos.of(way.places()[way.places().length - 1]));
    }
}
