package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.drop.DropTerrain;
import com.synsenetwork.vanadium.drop.TaggedBlock;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real turns on a real pool. This thread is the server's. */
@Timeout(60)
final class FallTurnTest {
    private static final int WORKERS = 2;
    private static final long SLOT_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final Vec3 IN_THE_AIR = FallScene.LANDED.add(0.0, 3.0, 0.0);
    private static final UUID BLOCK = new UUID(1, 1);
    private static final UUID OTHER_BLOCK = new UUID(1, 2);

    /** Holds the turns of one falling block until it is opened. */
    private static final class Hold implements FallGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void drafted(UUID block, Vec3 published, Vec3 planned) {
            if (block.equals(BLOCK)) {
                this.entered.countDown();
                await(this.released, "the turn was not released");
            }
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 64);
    private final DropTerrain terrain = DropTerrain.stone();
    private final TurnClock clock = new TurnClock(1, SLOT_NANOS);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final FallSimulation simulation = new FallSimulation(this.publications, WORKERS, this.clock, _ -> true,
            (_, _) -> this.terrain, FallScene.BLOCKS, FallScene.MIN_Y, FallScene.MAX_Y);
    private final PublishedFalls falls = new PublishedFalls(this.publications, this.publications.publisher(WORKERS),
            0);
    private final Hold hold = new Hold();

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.hold.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void aBlockFallsWithoutAnybodysSignalUntilVanillaHasToLandIt() {
        FallTurn fall = this.create(BLOCK, IN_THE_AIR);
        TurnHandle handle = this.admit(fall, 0);

        await(() -> state(fall).handedBack(), "the block does not come down");
        FallState last = state(fall);
        assertTrue(last.pose().position().y > FallScene.LANDED.y, "a turn has landed the block");
        assertTrue(last.time() > 1);

        handle.signal();
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 5 && this.pool.runningTurns().isEmpty(), "a turn did not end");
        assertEquals(last, state(fall), "a block that was handed back has moved");
    }

    /** The neighbour has the same home, which is stuck. */
    @Test
    void aHeldTurnHoldsUpNobodyElseAndIsNotSeen() {
        this.simulation.setGate(this.hold);
        FallTurn held = this.create(BLOCK, IN_THE_AIR);
        FallTurn neighbour = this.create(OTHER_BLOCK, IN_THE_AIR);
        FallState before = state(held);
        int home = this.admit(held, 0).home();
        await(this.hold.entered, "the turn did not come");

        assertEquals(home, this.admit(neighbour, home).home());
        await(() -> state(neighbour).handedBack(), "the other block did not come down");
        assertEquals(before, state(held));

        this.hold.released.countDown();
        await(() -> state(held).handedBack(), "the block that was held did not come down");
    }

    /** A piston pushed the entity while its turn was held, and the block got other turns where it is by then. */
    @Test
    void anOldTurnDoesNotOverwriteALaterLife() {
        this.simulation.setGate(this.hold);
        FallTurn old = this.create(BLOCK, IN_THE_AIR);
        TurnHandle handle = this.admit(old, 0);
        await(this.hold.entered, "the turn did not come");

        handle.retire();
        this.falls.retire(old);
        assertNull(old.state());
        FallTurn later = this.create(BLOCK, IN_THE_AIR.add(3.0, 0.0, 3.0));
        FallState before = state(later);
        this.falls.retire(old);
        assertEquals(before, state(later), "retiring the old life again has touched the later one");

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the old turn did not end");
        assertEquals(before, state(later));
        assertNull(old.state());
        assertFalse(handle.signal());
    }

    /** It has landed, or is gone with its chunk. */
    @Test
    void aTurnUnderWayDoesNotBringARetiredBlockBack() {
        this.simulation.setGate(this.hold);
        FallTurn fall = this.create(BLOCK, IN_THE_AIR);
        TurnHandle handle = this.admit(fall, 0);
        await(this.hold.entered, "the turn did not come");
        handle.retire();
        this.falls.retire(fall);

        this.hold.released.countDown();
        await(() -> this.pool.runningTurns().isEmpty(), "the turn did not end");
        assertNull(fall.state());
        assertNull(this.publications.slots().find(0, FallState.KIND, BLOCK.getMostSignificantBits(),
                BLOCK.getLeastSignificantBits()), "the block has left something behind");
    }

    /** As {@link FallTurns#reloadMaterials} does it. */
    @Test
    void aLaterTurnKnowsReloadedTags() {
        try (TaggedBlock _ = new TaggedBlock(Blocks.TORCH, BlockTags.FALL_DAMAGE_RESETTING)) {
            this.simulation.setBlocks(FallBlocks.ofRegisteredBlocks());
        }
        BlockPos torch = BlockPos.containing(FallScene.LANDED).above();
        this.terrain.place(torch, Blocks.TORCH.defaultBlockState());
        FallTurn fall = this.create(BLOCK, IN_THE_AIR);
        this.admit(fall, 0);

        await(() -> state(fall).handedBack(), "the block does not come down");
        assertTrue(state(fall).pose().position().y >= torch.getY() + 1, "a turn has passed the tagged block");
    }

    @Test
    void aBlockHasOneLifeAtATime() {
        FallTurn first = this.create(BLOCK, IN_THE_AIR);
        assertNull(this.tryCreate(BLOCK, FallScene.LANDED));
        assertEquals(IN_THE_AIR, state(first).pose().position());

        this.falls.retire(first);
        this.create(BLOCK, FallScene.LANDED);
    }

    /** In this thread, which no worker's turn meets here: a frozen clock sets no timer. */
    @Test
    void aBlockHasOneTurnPerSlot() {
        await(() -> this.clock.slot() > 1, "the clock stands still");
        this.clock.freeze();
        FallTurn fall = this.create(BLOCK, IN_THE_AIR);
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, 0, fall));
        fall.run(handle, 0);
        FallState first = state(fall);
        assertEquals(this.clock.slot(), first.lastTurn());
        assertNotEquals(IN_THE_AIR, first.pose().position());

        fall.run(handle, 0);
        assertEquals(first, state(fall));
    }

    /** It stops at the edge, and goes on once the server thread has seen that the way is free. */
    @Test
    void aBlockGoesOnWhenItsRangeGrows() {
        DropRange narrow = new DropRange(FallScene.SIZE.box(IN_THE_AIR).inflate(0.5));
        FallTurn fall = Objects.requireNonNull(this.falls.create(this.simulation, BLOCK,
                FallScene.fall(IN_THE_AIR, Vec3.ZERO, 0), narrow));
        this.admit(fall, 0);
        await(() -> state(fall).time() > 1, "the block does not fall");
        long slot = this.clock.slot();
        await(() -> this.clock.slot() > slot + 20, "the clock stands still");
        assertTrue(narrow.covers(FallScene.SIZE.box(state(fall).pose().position())));
        assertFalse(state(fall).handedBack());

        fall.setRange(FallScene.rangeAround(IN_THE_AIR));
        await(() -> state(fall).handedBack(), "the block did not go on");
    }

    private FallTurn create(UUID block, Vec3 position) {
        return Objects.requireNonNull(this.tryCreate(block, position), "the block was refused");
    }

    private @Nullable FallTurn tryCreate(UUID block, Vec3 position) {
        return this.falls.create(this.simulation, block, FallScene.fall(position, Vec3.ZERO, 0),
                FallScene.rangeAround(position));
    }

    private TurnHandle admit(FallTurn fall, int home) {
        TurnHandle handle = Objects.requireNonNull(this.pool.admit(TurnPriority.ORDINARY, home, fall));
        assertTrue(handle.signal());
        return handle;
    }

    private static FallState state(FallTurn fall) {
        return Objects.requireNonNull(fall.state());
    }
}
