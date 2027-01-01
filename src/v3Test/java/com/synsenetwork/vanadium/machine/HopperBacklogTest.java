package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A line of hoppers that is too long for one exchange. Each has pushed one item into the next before the server thread
 * looks at it, in the order of the line, so that each transfer starts from what the one before it made. The level
 * ticks the last hopper first: whatever it asks for comes at the very end.
 */
@Timeout(60)
final class HopperBacklogTest {
    private static final int WORKERS = 2;
    /** The publishers after the workers'. */
    private static final int HOST = WORKERS;
    private static final int TEST_WORKER = WORKERS + 1;

    private static final long NOW = 100;

    /** More than one exchange can go back through. */
    private static final int LENGTH = HopperMirrors.MAX_STEPS + HopperMirrors.MAX_STEPS / 2;
    /** A hopper in the line whose surroundings change before its transfer is installed. */
    private static final int CHANGED = 20;

    private final Publications publications = new Publications(WORKERS + 2, 8, 16);
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnClock clock = new TurnClock(0, 1_000_000);
    private final TurnPool pool = new TurnPool(WORKERS, 2 * LENGTH, 1,
            (handle, thrown) -> this.failure.compareAndSet(null, thrown));
    /** By packed hopper position, as the level would find them. */
    private final Long2ObjectOpenHashMap<HopperRoute> routes = new Long2ObjectOpenHashMap<>();
    /** How often the mirrors looked around a hopper that wasn't ticking. */
    private int lookups;
    /** The pool's turns stay held: the test takes them. */
    private final HopperMirrors mirrors = new HopperMirrors(0, this.publications, this.publications.publisher(HOST),
            this.pool, this.clock, _ -> false, this::lookUp);

    /** The hoppers of the line and the chest at its end. */
    private final List<Container> containers = new ArrayList<>();
    private final List<MirroredHopper> hoppers = new ArrayList<>();

    @BeforeAll
    @SuppressWarnings("deprecation")
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        Items.DIRT.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
    }

    @BeforeEach
    void fillBacklog() {
        for (int i = 0; i < LENGTH; i++) {
            this.containers.add(new TestHopper(1));
        }
        this.containers.add(new SimpleContainer(27));
        for (int i = 0; i < LENGTH; i++) {
            HopperRoute route = new HopperRoute(position(i), this.containers.get(i), position(i + 1),
                    this.containers.get(i + 1), 0, null);
            this.routes.put(route.hopperPosition(), route);
            this.hoppers.add(Objects.requireNonNull(this.mirrors.admit(route)));
        }
        for (MirroredHopper hopper : this.hoppers) {
            this.tick(hopper, NOW);
        }

        for (MirroredHopper hopper : this.hoppers) {
            Plan plan = this.publications.newPlan();
            assertTrue(hopper.turn.dueAt(plan) <= NOW);
            assertTrue(hopper.turn.move(plan, NOW));
            assertEquals(PublishResult.APPLIED, this.publications.publisher(TEST_WORKER).publish(plan));
        }
        this.lookups = 0;
    }

    @AfterEach
    void endTurns() {
        this.mirrors.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private static long position(int index) {
        return BlockPos.asLong(index, 1, 0);
    }

    private @Nullable HopperRoute lookUp(long position) {
        this.lookups++;
        return this.routes.get(position);
    }

    private int dirt() {
        int dirt = 0;
        for (Container container : this.containers) {
            dirt += container.countItem(Items.DIRT);
        }
        return dirt;
    }

    /** Transfers that are in the live containers or refused. */
    private long ended() {
        return this.mirrors.installedTransfers() + this.mirrors.refusedTransfers();
    }

    /** What the level does for one hopper. */
    private void tick(MirroredHopper hopper, long time) {
        MirroredContainer own = hopper.hopper();
        if (this.mirrors.isCoolingDown(hopper, own.live(), time)) {
            this.mirrors.countDown(hopper, time, time);
            return;
        }

        HopperRoute route = this.routes.get(own.position());
        if (route == null) {
            assertTrue(this.mirrors.release(hopper, time, time));
        } else {
            this.mirrors.exchange(hopper, route, time, time);
        }
    }

    /** One tick of the level. No hopper may take more than its steps, nor any item appear or get lost. */
    private void tickLevel(long time, int dirt) {
        for (int i = LENGTH - 1; i >= 0; i--) {
            MirroredHopper hopper = this.hoppers.get(i);
            if (this.mirrors.find(position(i)) != hopper) {
                continue;
            }

            long installedBefore = this.mirrors.installedTransfers();
            int lookupsBefore = this.lookups;
            this.tick(hopper, time);
            long steps = this.mirrors.installedTransfers() - installedBefore + this.lookups - lookupsBefore;
            assertTrue(steps <= HopperMirrors.MAX_STEPS, () -> "one hopper's tick took " + steps + " steps");
            assertEquals(dirt, this.dirt());
        }
        this.mirrors.sweep(time, time);
    }

    /** Ticks until no transfer waits any more. Returns the time of the last tick. Each tick has to end some. */
    private long tickUntilAllEnded(int dirt) {
        long time = NOW;
        while (this.ended() < LENGTH) {
            long endedBefore = this.ended();
            time++;
            this.tickLevel(time, dirt);
            assertTrue(this.ended() > endedBefore, "a whole tick of the level ended no transfer");
        }
        assertEquals(LENGTH, this.ended());
        for (MirroredHopper hopper : this.hoppers) {
            assertNull(hopper.oldestPending());
        }
        return time;
    }

    /** The last hopper can't reach the first transfer, and leaves everything as it was. */
    @Test
    void exchangeStopsAfterItsSteps() {
        this.tick(this.hoppers.getLast(), NOW + 1);
        assertEquals(HopperMirrors.MAX_STEPS, this.lookups);
        assertEquals(0, this.ended());
        for (int i = 0; i < LENGTH; i++) {
            assertEquals(1, this.containers.get(i).countItem(Items.DIRT));
        }
        assertEquals(0, this.containers.getLast().countItem(Items.DIRT));
    }

    /** What one hopper has found to wait, the others don't look for again in the same tick. */
    @Test
    void hoppersDoNotGoBackTheSameWayInOneTick() {
        this.tickLevel(NOW + 1, LENGTH);
        assertTrue(this.lookups < LENGTH, () -> this.lookups + " lookups for " + LENGTH + " hoppers");
        assertTrue(this.mirrors.installedTransfers() > 0);
    }

    @Test
    void longLineIsInstalledOverSeveralTicks() {
        this.tickUntilAllEnded(LENGTH);
        assertEquals(LENGTH, this.mirrors.installedTransfers());
        assertEquals(0, this.containers.getFirst().countItem(Items.DIRT));
        for (int i = 1; i <= LENGTH; i++) {
            assertEquals(1, this.containers.get(i).countItem(Items.DIRT));
        }
    }

    /** A player empties a hopper in the middle. What came before it is installed all the same, and nothing after it. */
    @Test
    void changedContainerRefusesOnlyWhatCameAfterIt() {
        this.containers.get(CHANGED).removeItem(0, 1);
        long time = this.tickUntilAllEnded(LENGTH - 1);

        // The hopper before the changed one couldn't push.
        int installed = CHANGED - 1;
        assertEquals(installed, this.mirrors.installedTransfers());
        assertEquals(LENGTH - installed, this.mirrors.refusedTransfers());
        assertEquals(2, this.containers.get(CHANGED - 1).countItem(Items.DIRT));
        assertEquals(0, this.containers.get(CHANGED).countItem(Items.DIRT));
        assertEquals(0, this.containers.getLast().countItem(Items.DIRT));
        this.checkMovesAgain(this.hoppers.get(CHANGED - 1), time + 1, LENGTH - 1);
    }

    /** Redstone stops a hopper in the middle while the others wait for it, and lets it go again afterwards. */
    @Test
    void releasedHopperLetsTheLineGoOn() {
        HopperRoute route = Objects.requireNonNull(this.routes.remove(position(CHANGED)));
        long time = this.tickUntilAllEnded(LENGTH);
        assertNull(this.mirrors.find(position(CHANGED)));
        assertEquals(0, this.containers.getLast().countItem(Items.DIRT));

        this.routes.put(route.hopperPosition(), route);
        MirroredHopper back = Objects.requireNonNull(this.mirrors.admit(route));
        this.hoppers.set(CHANGED, back);
        this.checkMovesAgain(back, time + 1, LENGTH);
    }

    /** The turn goes on from the live containers once the level has ticked, and its transfer is installed. */
    private void checkMovesAgain(MirroredHopper hopper, long time, int dirt) {
        this.tickLevel(time, dirt);
        long installedBefore = this.mirrors.installedTransfers();
        Plan plan = this.publications.newPlan();
        assertTrue(hopper.turn.dueAt(plan) <= time);
        assertTrue(hopper.turn.move(plan, time));
        assertEquals(PublishResult.APPLIED, this.publications.publisher(TEST_WORKER).publish(plan));

        this.tickLevel(time + 1, dirt);
        assertEquals(installedBefore + 1, this.mirrors.installedTransfers());
    }
}
