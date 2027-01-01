package com.synsenetwork.vanadium.projectile;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. What it changes of the terrain counts as changed once it publishes a revision. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class ArrowFlightTest {
    private static final int WORKERS = 2;
    private static final Kind<FlightTerrain> TERRAIN = Kind.inMemory(1, "test terrain");
    private static final Vec3 START = new Vec3(0.5, 4.5, 0.5);
    private static final Vec3 EAST = new Vec3(3.0, 0.0, 0.0);
    private static final BlockPos IN_THE_WAY = new BlockPos(2, 4, 0);

    private record Flying(ArrowFlight flight, TurnHandle handle) {
        FlightStep submit(Vec3 from) {
            FlightStep step = new FlightStep(from, EAST);
            this.flight.submit(step);
            assertTrue(this.handle.signal());
            return step;
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final Slot<FlightTerrain> terrain = this.publications.slots().slot(new SlotKey<>(0, TERRAIN, 0));

    /** Holds the first step of this arrow, and lets all others pass. */
    private final UUID slow = UUID.randomUUID();
    private final AtomicBoolean held = new AtomicBoolean();
    private final CountDownLatch holding = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void begin() {
        this.publish(new FlightTerrain());
    }

    @AfterEach
    void close() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private void publish(FlightTerrain next) {
        Plan plan = this.publications.newPlan();
        Image<FlightTerrain> image = plan.require(this.terrain);
        if (image.isPresent()) {
            plan.update(image, next);
        } else {
            plan.create(image, next);
        }
        assertEquals(PublishResult.APPLIED, this.publications.publisher(WORKERS).publish(plan));
    }

    private void holdSlow(UUID arrow, @Nullable BlockHitResult hit) {
        if (arrow.equals(this.slow) && this.held.compareAndSet(false, true)) {
            this.holding.countDown();
            Threads.await(this.release);
        }
    }

    private TerrainView view(Plan plan) {
        return (x, y, z) -> Objects.requireNonNull(plan.require(this.terrain).value()).section(x, y, z);
    }

    /** All have the same home, where the slow one would be in the way of the others. */
    private Flying add(UUID arrow) {
        ArrowFlight flight = new ArrowFlight(arrow, FlightTerrain.PATHS, this::holdSlow, this.publications.newPlan(),
                this::view);
        return new Flying(flight, Objects.requireNonNull(this.pool.admit(TurnPriority.PLAYER, 0, flight)));
    }

    private static BlockHitResult await(FlightStep step) {
        Threads.await(step::isTraced, "the step was not traced");
        return Objects.requireNonNull(step.hit());
    }

    @Test
    void aHeldArrowHoldsNoOther() {
        this.publish(new FlightTerrain().place(new BlockPos(7, 4, 0), Blocks.STONE.defaultBlockState()));
        FlightStep slowStep = this.add(this.slow).submit(START);
        Threads.await(this.holding);

        Flying other = this.add(UUID.randomUUID());
        Vec3 position = START;
        BlockHitResult hit = await(other.submit(position));
        int steps = 1;
        while (hit.getType() == HitResult.Type.MISS) {
            position = hit.getLocation();
            hit = await(other.submit(position));
            steps++;
        }
        assertEquals(3, steps);
        assertEquals(new BlockPos(7, 4, 0), hit.getBlockPos());
        assertFalse(slowStep.isTraced());

        this.release.countDown();
        assertEquals(HitResult.Type.MISS, await(slowStep).getType());
    }

    /** The answer comes, for nobody waits for the turn to try again, but the host can tell that it is old. */
    @Test
    void anAnswerInOldTerrainIsNotCurrent() {
        Flying slow = this.add(this.slow);
        FlightStep old = slow.submit(START);
        Threads.await(this.holding);
        this.publish(new FlightTerrain().place(IN_THE_WAY, Blocks.STONE.defaultBlockState()));
        this.release.countDown();

        assertEquals(HitResult.Type.MISS, await(old).getType());
        assertFalse(slow.flight().isCurrent());

        FlightStep next = slow.submit(START);
        assertEquals(IN_THE_WAY, await(next).getBlockPos());
        assertTrue(slow.flight().isCurrent());

        // Also after the turn has ended.
        this.publish(new FlightTerrain());
        assertFalse(slow.flight().isCurrent());
    }

    /** As when the arrow is pushed while its turn is held. */
    @Test
    void aStepThatTookTheOldOnesPlaceIsTraced() {
        Flying slow = this.add(this.slow);
        FlightStep old = slow.submit(START);
        Threads.await(this.holding);
        Vec3 moved = START.add(0, 0, 5);
        FlightStep next = slow.submit(moved);
        assertFalse(next.beginsWith(START, EAST));
        this.release.countDown();

        assertEquals(moved.add(EAST), await(next).getLocation());
        assertTrue(slow.flight().isCurrent());
        assertEquals(START.add(EAST), await(old).getLocation());
    }

    @Test
    void missingTerrainIsAnsweredToo() {
        FlightTerrain incomplete = new FlightTerrain();
        incomplete.takeAway(SectionPos.of(0, 0, 0));
        this.publish(incomplete);

        FlightStep step = this.add(UUID.randomUUID()).submit(START);
        Threads.await(step::isTraced, "the step was not traced");
        assertNull(step.hit());
    }
}
