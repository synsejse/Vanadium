package com.synsenetwork.vanadium.demand;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.TriState;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Players who come, move and leave, without a level. The test's thread is the host, and the turns are real. */
@Timeout(60)
final class PlayerDemandTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int WORKERS = 2;
    private static final int VIEW = 3;
    private static final int SIDE = 2 * VIEW + 1;

    /** One life of a player. Another one is another object, also in the same chunk. */
    private static final class Walker {
        private int chunkX;
        private int chunkZ;

        private Walker(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        private ChunkSquare square(int radius) {
            return new ChunkSquare(this.chunkX, this.chunkZ, radius);
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, 1024, 1,
            (_, thrown) -> this.failure.compareAndSet(null, thrown));
    private final CountedTickets tickets = new CountedTickets();
    private final PlayerDemand demand = new PlayerDemand(this.pool, this.tickets, VIEW);

    /** Plans for this centre are held until the release, by packed position. */
    private volatile long heldCentre = ChunkPos.INVALID_CHUNK_POS;
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    PlayerDemandTest() {
        this.demand.setGate((chunkX, chunkZ) -> {
            if (ChunkPos.pack(chunkX, chunkZ) == this.heldCentre) {
                this.held.countDown();
                Threads.await(this.release);
            }
        });
    }

    @AfterEach
    void close() {
        this.release.countDown();
        this.demand.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private Walker join(int chunkX, int chunkZ) {
        Walker walker = new Walker(chunkX, chunkZ);
        this.demand.addPlayer(chunkX, chunkZ, walker);
        return walker;
    }

    private void leave(Walker walker) {
        this.demand.removePlayer(walker.chunkX, walker.chunkZ, walker);
    }

    private void move(Walker walker, int chunkX, int chunkZ) {
        this.leave(walker);
        walker.chunkX = chunkX;
        walker.chunkZ = chunkZ;
        this.demand.addPlayer(chunkX, chunkZ, walker);
    }

    private void settle() {
        Threads.await(() -> {
            this.demand.pump();
            return this.demand.isIdle();
        }, "the players' chunks did not settle");
    }

    private void awaitInstalled(long plans) {
        Threads.await(() -> {
            this.demand.pump();
            return this.demand.progress().installed() >= plans;
        }, "a plan was not installed");
    }

    private static LongOpenHashSet chunksNear(int radius, Iterable<Walker> walkers) {
        LongOpenHashSet chunks = new LongOpenHashSet();
        for (Walker walker : walkers) {
            chunks.addAll(LongOpenHashSet.of(
                    SquareChange.between(null, walker.square(radius)).entering()));
        }
        return chunks;
    }

    /** Exactly the chunks near these players have tickets, and mobs can spawn just where vanilla lets them. */
    private void assertServes(int viewDistance, List<Walker> walkers) {
        assertEquals(chunksNear(viewDistance, walkers), this.tickets.present);

        LongOpenHashSet spawning = chunksNear(NaturalSpawner.SPAWN_DISTANCE_CHUNK, walkers);
        LongOpenHashSet close = chunksNear(NaturalSpawner.INSCRIBED_SQUARE_SPAWN_DISTANCE_CHUNK, walkers);
        assertEquals(spawning.size(), this.demand.spawnChunkCount());
        LongOpenHashSet listed = new LongOpenHashSet();
        for (LongIterator chunks = this.demand.spawnChunks(); chunks.hasNext(); ) {
            long chunk = chunks.nextLong();
            listed.add(chunk);
            assertEquals(close.contains(chunk) ? TriState.TRUE : TriState.DEFAULT,
                    this.demand.hasPlayersNearby(chunk));
        }
        assertEquals(spawning, listed);
        assertEquals(TriState.FALSE, this.demand.hasPlayersNearby(ChunkPos.pack(500, -500)));
    }

    @Test
    void aStepAcrossZeroMovesOnlyTheEdges() {
        Walker walker = this.join(0, 0);
        this.settle();
        this.assertServes(VIEW, List.of(walker));
        assertEquals(ChunkPos.pack(0, 0), this.tickets.added.getLong(0));

        this.tickets.forget();
        this.move(walker, -1, 0);
        this.settle();
        this.assertServes(VIEW, List.of(walker));
        assertEquals(SIDE, this.tickets.added.size());
        assertEquals(SIDE, this.tickets.removed);
    }

    @Test
    void aHeldPlanDelaysNobodyElse() {
        this.heldCentre = ChunkPos.pack(100, 100);
        Walker stuck = this.join(0, 0);
        Walker other = this.join(-50, 0);
        this.settle();

        this.move(stuck, 100, 100);
        Threads.await(this.held);
        this.move(other, -80, 0);
        this.awaitInstalled(3);
        Threads.await(() -> {
            this.demand.pump();
            return this.tickets.present.equals(chunksNear(VIEW, List.of(new Walker(0, 0), other)));
        }, "the other player waited for the held plan, or the held one lost its chunks");

        this.release.countDown();
        this.settle();
        this.assertServes(VIEW, List.of(stuck, other));
    }

    @Test
    void anObsoletePlanIsNeverInstalled() {
        Walker walker = this.join(0, 0);
        this.settle();
        this.tickets.forget();

        this.heldCentre = ChunkPos.pack(40, 40);
        this.move(walker, 40, 40);
        Threads.await(this.held);
        this.move(walker, 80, 80);
        this.move(walker, 2, 0);
        this.demand.pump();
        this.release.countDown();
        this.settle();

        this.assertServes(VIEW, List.of(walker));
        // Two columns further on, and nothing of the places in between.
        assertEquals(2 * SIDE, this.tickets.added.size());
        assertEquals(1, this.demand.progress().refused());
    }

    @Test
    void sharedChunksStayUntilTheLastPlayerLeaves() {
        Walker first = this.join(0, 0);
        Walker beside = this.join(2, 0);
        Walker together = this.join(0, 0);
        this.settle();
        this.assertServes(VIEW, List.of(first, beside));

        this.tickets.forget();
        this.leave(first);
        this.settle();
        assertEquals(0, this.tickets.removed);

        this.leave(together);
        this.settle();
        assertEquals(2 * SIDE, this.tickets.removed);
        this.assertServes(VIEW, List.of(beside));

        this.leave(beside);
        this.settle();
        this.assertServes(VIEW, List.of());
    }

    /** Another life at the same place, whose plan comes long after the end of the first. */
    @Test
    void aRespawnInPlaceKeepsTheTickets() {
        Walker old = this.join(-7, 5);
        this.settle();
        this.tickets.forget();

        this.heldCentre = ChunkPos.pack(-7, 5);
        this.leave(old);
        Walker respawned = this.join(-7, 5);
        Threads.await(this.held);
        this.awaitInstalled(2);
        this.demand.pump();
        assertEquals(0, this.tickets.removed);

        this.release.countDown();
        this.settle();
        this.assertServes(VIEW, List.of(respawned));
        assertEquals(0, this.tickets.removed);
        assertEquals(0, this.tickets.added.size());
    }

    /** The first one takes a source of its own there, and the last one's ends. */
    @Test
    void aGroupThatMovesTogetherLeavesNothingBehind() {
        List<Walker> group = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            group.add(this.join(-1, -1));
        }
        this.settle();
        this.tickets.forget();

        for (Walker walker : group) {
            this.move(walker, 0, -1);
        }
        this.settle();
        this.assertServes(VIEW, group);
        assertEquals(SIDE, this.tickets.added.size());
        assertEquals(SIDE, this.tickets.removed);
    }

    /** As in vanilla, a player who only changes their height is removed and added in the same chunk. */
    @Test
    void aMoveWithinTheChunkAsksForNothing() {
        Walker walker = this.join(3, -3);
        this.settle();
        DemandProgress before = this.demand.progress();

        this.move(walker, 3, -3);
        this.settle();
        assertEquals(before, this.demand.progress());
        this.assertServes(VIEW, List.of(walker));
    }

    @Test
    void theViewDistanceGrowsAndShrinks() {
        List<Walker> walkers = List.of(this.join(0, 0), this.join(-4, 1));
        this.settle();
        for (int distance : new int[]{VIEW + 2, 2, VIEW}) {
            this.demand.setViewDistance(distance);
            this.settle();
            this.assertServes(distance, walkers);
        }
    }

    @Test
    void slowChunksOfOnePlayerDelayNobodyElse() {
        for (long chunk : chunksNear(VIEW, List.of(new Walker(0, 0)))) {
            this.tickets.slow.add(chunk);
        }
        Walker explorer = this.join(0, 0);
        this.awaitInstalled(1);
        this.demand.pump();
        assertEquals(PlayerDemand.MAX_LOADING_PER_SOURCE, this.tickets.present.size());

        Walker other = this.join(50, 50);
        Threads.await(() -> {
            this.demand.pump();
            return this.tickets.present.containsAll(chunksNear(VIEW, List.of(other)));
        }, "the other player's chunks waited for the explorer's");
        assertEquals(PlayerDemand.MAX_LOADING_PER_SOURCE + SIDE * SIDE, this.tickets.present.size());
        // Nothing can be done until a chunk is ready, and so the server may sleep.
        this.demand.pump();
        assertFalse(this.demand.isUnfinished());

        // What the explorer leaves without a ticket never gets one, and what still is on its way loses its own.
        this.move(explorer, 0, 100);
        this.settle();
        this.assertServes(VIEW, List.of(explorer, other));
    }

    @Test
    void soManyChunksAreOnTheirWayAtATime() {
        int sources = PlayerDemand.MAX_LOADING / PlayerDemand.MAX_LOADING_PER_SOURCE + 2;
        List<Walker> walkers = new ArrayList<>();
        for (int i = 0; i < sources; i++) {
            walkers.add(this.join(20 * i, -20 * i));
        }
        LongOpenHashSet chunks = chunksNear(VIEW, walkers);
        this.tickets.slow.addAll(chunks);
        this.awaitInstalled(sources);
        this.demand.pump();
        assertEquals(PlayerDemand.MAX_LOADING, this.tickets.present.size());

        this.tickets.slow.clear();
        this.settle();
        this.assertServes(VIEW, walkers);
    }

    @Test
    void aLargeSquareLeavesInParts() {
        int viewDistance = 32;
        this.demand.setViewDistance(viewDistance);
        Walker walker = this.join(0, 0);
        this.settle();
        this.assertServes(viewDistance, List.of(walker));

        this.tickets.forget();
        this.leave(walker);
        Threads.await(() -> {
            int before = this.tickets.removed;
            this.demand.pump();
            assertTrue(this.tickets.removed - before <= PlayerDemand.MAX_DEPARTED, "a pump removed too many");
            boolean isPartlyGone = this.tickets.removed > 0 && !this.tickets.present.isEmpty();
            assertEquals(isPartlyGone, this.demand.isUnfinished());
            return this.demand.isIdle();
        }, "the chunks did not leave");
        this.assertServes(viewDistance, List.of());
    }

    /** Steps, jumps, ends and new lives, with other numbers of pumps in between, against a search through all. */
    @Test
    void aWanderingCrowdEndsUpWithItsChunks() {
        Random random = new Random(20270101);
        List<Walker> walkers = new ArrayList<>();
        int viewDistance = VIEW;
        for (int step = 1; step <= 4000; step++) {
            int choice = random.nextInt(100);
            if (walkers.isEmpty() || choice < 6 && walkers.size() < 24) {
                walkers.add(this.join(random.nextInt(-12, 12), random.nextInt(-12, 12)));
            } else {
                Walker walker = walkers.get(random.nextInt(walkers.size()));
                if (choice < 11) {
                    this.leave(walker);
                    walkers.remove(walker);
                } else if (choice < 16) {
                    this.move(walker, random.nextInt(-60, 60), random.nextInt(-60, 60));
                } else if (choice < 17) {
                    viewDistance = random.nextInt(2, 7);
                    this.demand.setViewDistance(viewDistance);
                } else {
                    this.move(walker, walker.chunkX + random.nextInt(-1, 2), walker.chunkZ + random.nextInt(-1, 2));
                }
            }

            if (random.nextInt(3) == 0) {
                this.demand.pump();
            }
            if (step % 100 == 0) {
                this.settle();
                this.assertServes(viewDistance, walkers);
            }
        }
    }

    @Test
    void theHostPlansForThoseWithoutATurn() {
        Walker early = this.join(0, 0);
        this.settle();
        this.pool.close();

        this.move(early, 1, 0);
        Walker late = this.join(-20, 0);
        this.settle();
        this.assertServes(VIEW, List.of(early, late));
        assertEquals(2, this.demand.progress().plannedByHost());
    }

    /** What vanilla still does then is its own, and the players who leave at last have been counted nowhere else. */
    @Test
    void aClosedDemandKeepsWhatItHas() {
        Walker walker = this.join(0, 0);
        this.settle();
        this.tickets.forget();

        this.demand.close();
        this.demand.close();
        this.assertServes(VIEW, List.of(walker));
        this.demand.setViewDistance(VIEW + 1);
        this.leave(walker);
        this.demand.pump();
        assertFalse(this.demand.isUnfinished());
        assertEquals(0, this.tickets.removed);
        assertEquals(0, this.tickets.added.size());
    }
}
