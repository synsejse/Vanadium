package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.blast.BlastTargets.Verdict;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the TNT. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PendingBlastsTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int WORKERS = 2;
    private static final int CAPACITY = 1024;
    private static final BlastOrigin HELD = new BlastOrigin(0.5, 64.5, 0.5, 3);

    /** The same place with other rays. */
    private static final BlastOrigin BESIDE = new BlastOrigin(0.5, 64.5, 0.5, 4);

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, CAPACITY, 1, (_, thrown) -> this.failure.set(thrown));
    private volatile BlastTerrain terrain = groundOf(Blocks.DIRT);
    private final BlastTracer tracer = new BlastTracer(new Publications(WORKERS + 1, 8, 16), WORKERS,
            _ -> (x, y, z) -> this.terrain.section(x, y, z), BlastTerrain.MATERIALS, BlastTerrain.MIN_Y,
            BlastTerrain.MAX_Y);
    private final PendingBlasts<String> pending = new PendingBlasts<>(this.tracer, this.pool);
    /** Like a real charge, the key must stay identical between ticks. */
    private final List<String> charges = new ArrayList<>();

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void close() {
        this.release.countDown();
        this.pending.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private static BlastTerrain groundOf(Block block) {
        BlastTerrain terrain = new BlastTerrain();
        for (BlockPos pos : BlockPos.betweenClosed(-8, 57, -8, 8, 63, 8)) {
            terrain.place(pos.immutable(), block.defaultBlockState());
        }
        return terrain;
    }

    /** Holds the turn that traces {@link #HELD}, before the host can see its result. */
    private void holdTrace() {
        this.tracer.setGate(origin -> {
            if (origin.equals(HELD)) {
                this.held.countDown();
                Threads.await(this.release);
            }
        });
    }

    private PendingBlast add(String tnt, BlastOrigin origin) {
        this.pending.add(tnt, origin);
        return Objects.requireNonNull(this.pending.ask(tnt));
    }

    /** All at one place, each with a seed of its own. */
    private List<PendingBlast> addMany(String name, int count, double y) {
        List<PendingBlast> added = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String charge = name + i;
            this.charges.add(charge);
            added.add(this.add(charge, new BlastOrigin(0.5, y, 0.5, 100 + i)));
        }
        return added;
    }

    private static BlastTurn awaitTraced(PendingBlast blast) {
        Threads.await(() -> blast.finishedTurn() != null, "a blast was not traced");
        return Objects.requireNonNull(blast.finishedTurn());
    }

    private static void assertTraced(BlastOrigin origin, BlastTerrain terrain, PendingBlast blast) {
        BlastTargets expected = Objects.requireNonNull(BlastTerrain.rays().trace(origin, terrain));
        BlastTargets actual = Objects.requireNonNull(awaitTraced(blast).targets());
        assertEquals(expected.reached(), actual.reached());
        assertArrayEquals(expected.positions(), actual.positions());
        assertArrayEquals(expected.stateIds(), actual.stateIds());
    }

    @Test
    void aHeldTraceDelaysNoBlastBesideIt() {
        this.holdTrace();
        PendingBlast first = this.add("held", HELD);
        PendingBlast second = this.add("beside", BESIDE);
        this.pending.endTick();
        Threads.await(this.held);

        assertTraced(BESIDE, this.terrain, second);
        assertNull(first.finishedTurn());

        // Nor one that only comes now.
        PendingBlast third = this.add("later", new BlastOrigin(0.5, 64.5, 0.5, 5));
        this.pending.ask("held");
        this.pending.endTick();
        awaitTraced(third);
        assertNull(first.finishedTurn());

        this.release.countDown();
        assertTraced(HELD, this.terrain, first);
    }

    @Test
    void aWallBuiltDuringATraceRefusesIt() {
        this.holdTrace();
        BlastTerrain old = this.terrain;
        PendingBlast blast = this.add("held", HELD);
        this.pending.endTick();
        Threads.await(this.held);

        BlastTerrain walled = groundOf(Blocks.DIRT);
        for (BlockPos pos : BlockPos.betweenClosed(-8, 63, -8, 8, 63, 8)) {
            walled.place(pos.immutable(), Blocks.OBSIDIAN.defaultBlockState());
        }
        this.terrain = walled;
        this.release.countDown();

        assertTraced(HELD, old, blast);
        BlastTargets traced = Objects.requireNonNull(awaitTraced(blast).targets());
        assertEquals(Verdict.SHIELDED, traced.verdict(walled::state, BlastTerrain.MATERIALS));

        this.pending.ask("held");
        this.pending.traceAgain(blast, HELD);
        assertNull(blast.finishedTurn());
        this.pending.endTick();
        assertTraced(HELD, walled, blast);
    }

    /** Its trace is still held then, and there is nothing that others could take for a crater. */
    @Test
    void aBlastWithoutItsTntIsForgotten() {
        this.holdTrace();
        this.add("held", HELD);
        this.pending.endTick();
        Threads.await(this.held);

        this.pending.endTick();
        assertNull(this.pending.ask("held"));
        PendingBlast other = this.add("beside", BESIDE);
        this.pending.endTick();
        assertTraced(BESIDE, this.terrain, other);
    }

    @Test
    void onlySoManyHaveATurnAtATime() {
        int more = 5;
        List<PendingBlast> blasts = this.addMany("tnt", PendingBlasts.MAX_TRACES + more, 64.5);
        this.pending.endTick();
        blasts.subList(0, PendingBlasts.MAX_TRACES).forEach(PendingBlastsTest::awaitTraced);
        for (PendingBlast queued : blasts.subList(PendingBlasts.MAX_TRACES, blasts.size())) {
            assertNull(queued.trace);
        }

        // One place comes free because a TNT explodes, and the others because theirs is gone.
        this.pending.remove(this.charges.getFirst());
        for (int i = more; i < blasts.size(); i++) {
            assertNotNull(this.pending.ask(this.charges.get(i)));
        }
        this.pending.endTick();
        blasts.subList(PendingBlasts.MAX_TRACES, blasts.size()).forEach(PendingBlastsTest::awaitTraced);
    }

    /** More than have a turn at a time, and all of them before the one that can be traced. */
    @Test
    void blastsInMissingTerrainLetOthersGoFirstAndAreNotLost() {
        double missingY = 200.5;
        BlastTerrain withHole = groundOf(Blocks.DIRT);
        withHole.takeAway(SectionPos.of(0, 12, 0));
        this.terrain = withHole;
        int count = PendingBlasts.MAX_TRACES + 1;
        this.addMany("stuck", count, missingY);
        PendingBlast other = this.add("other", BESIDE);

        // The queue has come round once after two ticks.
        for (int tick = 0; tick < 2; tick++) {
            this.pending.endTick();
            assertNotNull(this.pending.ask("other"));
            for (int i = 0; i < count; i++) {
                PendingBlast blast = Objects.requireNonNull(this.pending.ask(this.charges.get(i)));
                if (blast.trace != null) {
                    assertNull(awaitTraced(blast).targets());
                    this.pending.traceAgain(blast, blast.origin);
                }
            }
        }
        assertTraced(BESIDE, withHole, other);

        this.terrain = groundOf(Blocks.DIRT);
        for (int tick = 0; tick < 2; tick++) {
            this.pending.endTick();
            for (int i = 0; i < count; i++) {
                PendingBlast blast = this.pending.ask(this.charges.get(i));
                if (blast != null && blast.trace != null) {
                    assertNotNull(awaitTraced(blast).targets());
                    this.pending.remove(this.charges.get(i));
                }
            }
        }
        for (int i = 0; i < count; i++) {
            assertNull(this.pending.ask(this.charges.get(i)));
        }
    }

    @Test
    void aBlastWithoutRoomKeepsItsPlaceUntilATurnIsFree() {
        TurnHandle first = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
        }));
        TurnHandle last;
        do {
            last = this.pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> {
            });
        } while (last != null);

        PendingBlast blast = this.add("tnt", HELD);
        this.pending.endTick();
        assertNull(blast.trace);

        first.retire();
        this.pending.ask("tnt");
        this.pending.endTick();
        awaitTraced(blast);
    }

    @Test
    void aRepeatedlyRefusedBlastKeepsTracingOnWorkers() {
        PendingBlast blast = this.add("tnt", HELD);
        for (int refusals = 1; refusals <= 8; refusals++) {
            this.pending.endTick();
            awaitTraced(blast);
            this.pending.ask("tnt");
            this.pending.traceAgain(blast, HELD);
        }
        this.pending.endTick();
        awaitTraced(blast);
    }
}
