package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Turns without a server thread: this one stands in for it and for the event loop. Where the number of turns matters it
 * runs them itself, and the pool has no part in them.
 */
@Timeout(60)
final class PlayerMovesTest {
    private static final EntityDimensions PLAYER = EntityDimensions.scalable(0.6F, 1.8F);
    private static final Vec3 START = new Vec3(0.5, 0.0, 0.5);
    private static final double STEP = 0.125;
    private static final float STEP_HEIGHT = 0.6F;

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(2, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final WalkTerrain terrain = new WalkTerrain();
    private final Publications publications = new Publications(1, 8, 64);

    /** How often the turns have announced something. */
    private final AtomicInteger announced = new AtomicInteger();
    private final PlayerMoves moves = new PlayerMoves(new UUID(1, 1), this.publications.newPlan(),
            WalkTerrain.changingShapes(), this.announced::incrementAndGet);
    private final TurnHandle handle =
            Objects.requireNonNull(this.pool.admit(TurnPriority.PLAYER, 0, this.moves));
    private final CountDownLatch released = new CountDownLatch(1);

    private long sequence;

    @AfterEach
    void closePool() {
        // The close waits for a held turn, also when a check has failed.
        this.released.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private static MoveBase base(long life, long after, Vec3 position, TerrainView terrain) {
        return new MoveBase(life, after, position, PLAYER, STEP_HEIGHT, terrain);
    }

    private PlayerMove submit(@Nullable Vec3 position) {
        PlayerMove move = new PlayerMove(++this.sequence, position);
        this.moves.submit(move);
        return move;
    }

    /** So many steps in a row along x, from the start. */
    private List<PlayerMove> walk(int steps) {
        List<PlayerMove> walked = new ArrayList<>();
        for (int i = 1; i <= steps; i++) {
            walked.add(this.submit(START.add(i * STEP, 0.0, 0.0)));
        }
        return walked;
    }

    private void runTurn() {
        this.moves.run(this.handle, 0);
    }

    private static SolvedMove answer(PlayerMove move) {
        SolvedMove answer = move.answer();
        assertNotNull(answer);
        return answer;
    }

    /** More moves than one turn takes, and nobody handles any of them meanwhile. */
    @Test
    void aWalkIsWorkedOutWhileTheServerThreadDoesNothing() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        List<PlayerMove> walked = this.walk(40);
        this.handle.signal();

        await(() -> this.moves.solved() == 40, "the walk was not worked out");
        for (int i = 0; i < walked.size(); i++) {
            assertEquals(PLAYER.makeBoundingBox(START.add(i * STEP, 0.0, 0.0)), answer(walked.get(i)).from());
        }
    }

    @Test
    void aMoveThatOnlyTurnsTheHeadKeepsThePosition() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        PlayerMove turned = this.submit(null);
        PlayerMove walked = this.submit(START.add(STEP, 0.0, 0.0));
        this.runTurn();

        assertNull(turned.answer());
        assertEquals(PLAYER.makeBoundingBox(START), answer(walked).from());
    }

    /** As after a teleport in between: what is still queued begins from the new place. */
    @Test
    void anotherBaseAppliesToTheMovesAfterIt() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        List<PlayerMove> walked = this.walk(3);
        this.runTurn();
        SolvedMove first = answer(walked.get(0));
        SolvedMove second = answer(walked.get(1));

        Vec3 elsewhere = START.add(0.0, 0.0, 2.0);
        this.moves.finish(1);
        this.moves.setBase(base(2, 1, elsewhere, this.terrain));
        this.runTurn();

        assertEquals(first, walked.get(0).answer());
        assertEquals(2, answer(walked.get(1)).life());
        assertEquals(PLAYER.makeBoundingBox(elsewhere), answer(walked.get(1)).from());
        assertFalse(second.answers(2, second.from(), second.movement(), STEP_HEIGHT));
        assertEquals(2, answer(walked.get(2)).life());
    }

    /** The answer of a turn that was under way can't pass for one of the new life. */
    @Test
    void aTurnUnderWayIsRepeatedFromTheNewBase() {
        CountDownLatch entered = new CountDownLatch(1);
        TerrainView held = (x, y, z) -> {
            entered.countDown();
            await(this.released, "the turn was not released");
            return this.terrain.section(x, y, z);
        };
        this.moves.setBase(base(1, 0, START, held));
        PlayerMove move = this.submit(START.add(STEP, 0.0, 0.0));
        this.handle.signal();
        await(entered, "the turn did not come");

        Vec3 respawned = START.add(0.0, 0.0, 1.0);
        this.moves.setBase(base(2, 0, respawned, this.terrain));
        this.handle.signal();
        this.released.countDown();

        await(() -> this.moves.solved() == 2, "the move was not worked out again");
        assertEquals(2, answer(move).life());
        assertEquals(PLAYER.makeBoundingBox(respawned), answer(move).from());
    }

    @Test
    void withoutABaseNothingIsWorkedOut() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        this.moves.setBase(null);
        PlayerMove move = this.submit(START.add(STEP, 0.0, 0.0));
        this.runTurn();

        assertNull(move.answer());
        assertEquals(0, this.moves.solved());
    }

    @Test
    void handledMovesMakeRoomAndAreNotWorkedOut() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        List<PlayerMove> walked = this.walk(PlayerMoves.CAPACITY + 2);
        assertEquals(PlayerMoves.CAPACITY, this.moves.received());
        assertEquals(2, this.moves.refused());

        this.moves.finish(this.sequence);
        this.runTurn();
        assertEquals(0, this.moves.solved());
        assertNull(walked.getFirst().answer());

        // Two are missing before the first one, so only its end is known.
        PlayerMove afterGap = this.submit(START);
        PlayerMove next = this.submit(START.add(STEP, 0.0, 0.0));
        this.runTurn();
        assertEquals(2, this.moves.refused());
        assertNull(afterGap.answer());
        assertEquals(PLAYER.makeBoundingBox(START), answer(next).from());
    }

    @Test
    void aMoveThatMissedTerrainGetsAnAnswerOnceItIsThere() {
        TerrainSection missing = this.terrain.remove(0, 0, 0);
        assertNotNull(missing);
        this.moves.setBase(base(1, 0, START, this.terrain));
        PlayerMove move = this.submit(START.add(STEP, 0.0, 0.0));
        this.runTurn();
        assertNull(move.answer());
        assertEquals(0, this.moves.left());

        this.terrain.add(missing);
        this.runTurn();
        assertNotNull(move.answer());
    }

    /** Vanilla handles the water, and the turns go on from behind it if it lets the player through. */
    @Test
    void whatIsLeftToVanillaIsNotTriedAgain() {
        this.terrain.put(1, 0, 0, WalkTerrain.WATER);
        this.moves.setBase(base(1, 0, START, this.terrain));
        PlayerMove blocked = this.submit(START.add(0.5, 0.0, 0.0));
        this.runTurn();
        this.runTurn();

        assertNull(blocked.answer());
        assertEquals(1, this.moves.left());
        assertEquals(1, this.moves.ready());
    }

    /** What only turns the head needs no answer, and a move from before that has one. */
    @Test
    void movesAreAnnouncedInTheirOrder() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        this.submit(START.add(STEP, 0.0, 0.0));
        this.submit(null);
        this.runTurn();
        assertEquals(2, this.moves.ready());
        assertEquals(1, this.announced.get());

        // Nothing is left to go on with.
        this.moves.finish(2);
        this.runTurn();
        assertEquals(1, this.announced.get());
    }

    /** The server thread can begin with those that one turn has worked out, while the next turn goes on. */
    @Test
    void aLongWalkIsAnnouncedInParts() {
        this.moves.setBase(base(1, 0, START, this.terrain));
        this.walk(20);
        this.handle.signal();
        await(() -> this.moves.ready() == 20 && this.announced.get() == 2, "the walk was not announced twice");
    }

    /** A move whose end is known has its answer, but may not be made before the one that waits for terrain. */
    @Test
    void nothingIsAnnouncedBehindAMoveThatMissesTerrain() {
        TerrainSection missing = this.terrain.remove(1, 0, 0);
        assertNotNull(missing);
        Vec3 atBorder = new Vec3(14.0, 0.0, 0.5);
        this.moves.setBase(base(1, 0, atBorder, this.terrain));
        PlayerMove first = this.submit(atBorder.add(1.0, 0.0, 0.0));
        PlayerMove second = this.submit(atBorder);
        PlayerMove third = this.submit(atBorder.subtract(1.0, 0.0, 0.0));
        this.runTurn();
        assertNull(first.answer());
        assertNull(second.answer());
        assertNotNull(third.answer());
        assertEquals(0, this.moves.ready());
        assertEquals(0, this.announced.get());

        this.terrain.add(missing);
        this.runTurn();
        assertEquals(3, this.moves.ready());
        assertEquals(1, this.announced.get());
    }

    @Test
    void withoutABaseNothingIsAnnounced() {
        this.submit(START.add(STEP, 0.0, 0.0));
        this.runTurn();
        assertEquals(0, this.moves.ready());
        assertEquals(0, this.announced.get());
    }

    /** One player's turn is held with a worker, and another's moves are worked out and announced all the same. */
    @Test
    void aHeldPlayerHoldsNobodyElse() {
        CountDownLatch entered = new CountDownLatch(1);
        this.moves.setGate(_ -> {
            entered.countDown();
            await(this.released, "the turn was not released");
        });
        this.moves.setBase(base(1, 0, START, this.terrain));
        PlayerMove held = this.submit(START.add(STEP, 0.0, 0.0));
        this.handle.signal();
        await(entered, "the turn did not come");

        AtomicInteger otherAnnounced = new AtomicInteger();
        PlayerMoves other = new PlayerMoves(new UUID(2, 2), this.publications.newPlan(),
                WalkTerrain.changingShapes(), otherAnnounced::incrementAndGet);
        TurnHandle otherHandle = Objects.requireNonNull(this.pool.admit(TurnPriority.PLAYER, 0, other));
        other.setBase(base(1, 0, START, this.terrain));
        other.submit(new PlayerMove(1, START.add(0.0, 0.0, STEP)));
        otherHandle.signal();
        await(() -> otherAnnounced.get() > 0, "the other player's move was not announced");
        assertEquals(1, other.ready());
        assertNull(held.answer());
        assertEquals(0, this.moves.ready());

        this.released.countDown();
        await(() -> this.moves.ready() == 1, "the held move was not worked out after its release");
    }

    @Test
    void aPacketIsReadAsVanillaReadsIt() {
        assertEquals(new Vec3(3.0E7, -2.0E7, 1.5), PlayerMove.of(1,
                new ServerboundMovePlayerPacket.Pos(4.0E7, -3.0E7, 1.5, true, false)).position());
        assertNull(PlayerMove.of(1, new ServerboundMovePlayerPacket.Pos(Double.NaN, 0.0, 0.0, true, false))
                .position());
        assertNull(PlayerMove.of(1, new ServerboundMovePlayerPacket.Rot(90.0F, 0.0F, true, false)).position());
    }
}
