package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live containers against the hoppers' turns. Most tests hold the pool's turns and take their part themselves, so that
 * they say what happens between which two ticks.
 */
@Timeout(60)
final class HopperMirrorsTest {
    private static final int WORKERS = 2;
    /** The publishers after the workers'. */
    private static final int HOST = WORKERS;
    private static final int TEST_WORKER = WORKERS + 1;

    /** How often a player takes items out of the chest; rare enough that transfers get through in between. */
    private static final int DISTURBANCE_TICKS = 500;

    private static final long NOW = 100;
    private static final long CHEST = BlockPos.asLong(0, 0, 0);

    /** Vanilla's hopper, as far as the mirrors know it. */
    private static final class TestHopper extends SimpleContainer implements HopperAccess {
        private int cooldown;
        private long tickedGameTime;

        TestHopper(int dirt) {
            super(5);
            if (dirt > 0) {
                this.setItem(0, new ItemStack(Items.DIRT, dirt));
            }
        }

        @Override
        public int vanadium$cooldown() {
            return this.cooldown;
        }

        @Override
        public void vanadium$setCooldown(int ticks) {
            this.cooldown = ticks;
        }

        @Override
        public long vanadium$tickedGameTime() {
            return this.tickedGameTime;
        }

        @Override
        public void vanadium$setTickedGameTime(long gameTime) {
            this.tickedGameTime = gameTime;
        }
    }

    private final Publications publications = new Publications(WORKERS + 2, 8, 16);
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final TurnClock clock = new TurnClock(0, 1_000_000);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1,
            (handle, thrown) -> this.failure.compareAndSet(null, thrown));
    private final HopperMirrors mirrors = new HopperMirrors(0, this.publications, this.publications.publisher(HOST),
            this.pool, this.clock, _ -> this.running.get());

    @BeforeAll
    @SuppressWarnings("deprecation")
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        Items.DIRT.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
    }

    @AfterEach
    void endTurns() {
        this.mirrors.close();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private static HopperRoute route(int x, Container hopper, Container destination) {
        return new HopperRoute(BlockPos.asLong(x, 1, 0), hopper, CHEST, destination, 0, null);
    }

    private MirroredHopper admit(HopperRoute route) {
        MirroredHopper hopper = this.mirrors.admit(route);
        assertNotNull(hopper);
        return hopper;
    }

    /** One game tick of the hopper at a time at which it can move items; the clock's slots count with the game time. */
    private void tick(MirroredHopper hopper, HopperRoute route, long time) {
        assertTrue(hopper.follows(route));
        this.mirrors.exchange(hopper, route, time, time);
    }

    /** Plans the hopper's turn, and returns null if it has nothing to publish. */
    private @Nullable Plan plan(MirroredHopper hopper, long slot) {
        Plan plan = this.publications.newPlan();
        return hopper.turn.dueAt(plan) <= slot && hopper.turn.move(plan, slot) ? plan : null;
    }

    private PublishResult publish(@Nullable Plan plan) {
        assertNotNull(plan, "the hopper's turn moves nothing");
        return this.publications.publisher(TEST_WORKER).publish(plan);
    }

    private static int dirtIn(Container container) {
        return container.countItem(Items.DIRT);
    }

    @Test
    void transferReachesTheLiveContainersOnce() {
        TestHopper hopper = new TestHopper(2);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = route(0, hopper, chest);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);

        assertEquals(PublishResult.APPLIED, this.publish(this.plan(mirrored, NOW)));
        assertEquals(2, dirtIn(hopper));
        assertEquals(0, dirtIn(chest));
        // The next one has to wait until this one is installed, however late it is.
        assertNull(this.plan(mirrored, NOW + 100));

        this.tick(mirrored, route, NOW + 1);
        assertEquals(1, dirtIn(hopper));
        assertEquals(1, dirtIn(chest));
        assertEquals(7, hopper.vanadium$cooldown());
        this.tick(mirrored, route, NOW + 2);
        assertEquals(1, dirtIn(chest));
        assertEquals(1, this.mirrors.installedTransfers());

        assertTrue(this.mirrors.isCoolingDown(mirrored, hopper, NOW + 7));
        assertFalse(this.mirrors.isCoolingDown(mirrored, hopper, NOW + 8));
        assertNull(this.plan(mirrored, NOW + 7));
        assertNotNull(this.plan(mirrored, NOW + 8));
    }

    @Test
    void pushAndPullAreInstalledTogether() {
        SimpleContainer above = new SimpleContainer(new ItemStack(Items.DIRT, 3));
        TestHopper hopper = new TestHopper(1);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = new HopperRoute(BlockPos.asLong(0, 1, 0), hopper, CHEST, chest,
                BlockPos.asLong(0, 2, 0), above);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);
        this.publish(this.plan(mirrored, NOW));
        this.tick(mirrored, route, NOW + 1);
        assertEquals(2, dirtIn(above));
        assertEquals(1, dirtIn(hopper));
        assertEquals(1, dirtIn(chest));

        // Somebody empties the source: what was pushed into the chest doesn't count without it.
        this.publish(this.plan(mirrored, NOW + 8));
        above.setItem(0, ItemStack.EMPTY);
        this.tick(mirrored, route, NOW + 9);
        assertEquals(0, dirtIn(above));
        assertEquals(1, dirtIn(hopper));
        assertEquals(1, dirtIn(chest));
        assertEquals(1, this.mirrors.refusedTransfers());
    }

    @Test
    void changedContainerRefusesTheTransfer() {
        TestHopper hopper = new TestHopper(2);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = route(0, hopper, chest);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);
        this.publish(this.plan(mirrored, NOW));

        // As many, but something else.
        ItemStack named = new ItemStack(Items.DIRT, 2);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("a"));
        hopper.setItem(0, named);
        this.tick(mirrored, route, NOW + 1);
        assertEquals(2, dirtIn(hopper));
        assertEquals(0, dirtIn(chest));
        assertEquals(1, this.mirrors.refusedTransfers());

        // The turn goes on from what is there.
        this.publish(this.plan(mirrored, NOW + 1));
        this.tick(mirrored, route, NOW + 2);
        assertEquals(1, dirtIn(hopper));
        assertTrue(chest.getItem(0).has(DataComponents.CUSTOM_NAME));
    }

    @Test
    void replacedContainerRefusesTheTransfer() {
        TestHopper hopper = new TestHopper(2);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = route(0, hopper, chest);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);
        this.publish(this.plan(mirrored, NOW));

        SimpleContainer replacement = new SimpleContainer(27);
        this.tick(mirrored, route(0, hopper, replacement), NOW + 1);
        assertEquals(2, dirtIn(hopper));
        assertEquals(0, dirtIn(chest));
        assertEquals(0, dirtIn(replacement));
        assertEquals(1, this.mirrors.refusedTransfers());
    }

    @Test
    void competingHoppersFillOneChestInTurn() {
        TestHopper first = new TestHopper(1);
        TestHopper second = new TestHopper(1);
        SimpleContainer chest = new SimpleContainer(new ItemStack(Items.DIRT, 62));
        HopperRoute firstRoute = route(0, first, chest);
        HopperRoute secondRoute = route(1, second, chest);
        MirroredHopper firstMirrored = this.admit(firstRoute);
        MirroredHopper secondMirrored = this.admit(secondRoute);
        this.tick(firstMirrored, firstRoute, NOW);
        this.tick(secondMirrored, secondRoute, NOW);

        // Both have planned from the same chest.
        Plan firstPlan = this.plan(firstMirrored, NOW);
        Plan secondPlan = this.plan(secondMirrored, NOW);
        assertEquals(PublishResult.APPLIED, this.publish(firstPlan));
        assertEquals(PublishResult.RETRY, this.publish(secondPlan));
        assertNull(this.plan(secondMirrored, NOW));

        // The tick of the one that waits leaves the other's transfer alone.
        this.tick(secondMirrored, secondRoute, NOW + 1);
        assertEquals(62, dirtIn(chest));
        this.tick(firstMirrored, firstRoute, NOW + 1);
        assertEquals(63, dirtIn(chest));
        this.publish(this.plan(secondMirrored, NOW + 1));
        this.tick(secondMirrored, secondRoute, NOW + 2);
        assertEquals(64, dirtIn(chest));
        assertEquals(0, dirtIn(first) + dirtIn(second));
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    /** A hopper goes with a transfer that isn't installed. The chest must not stay closed to the others. */
    @Test
    void hopperThatIsNoLongerTickedGivesTheChestBack() {
        TestHopper gone = new TestHopper(1);
        TestHopper staying = new TestHopper(1);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute goneRoute = route(0, gone, chest);
        HopperRoute stayingRoute = route(1, staying, chest);
        MirroredHopper goneMirrored = this.admit(goneRoute);
        MirroredHopper stayingMirrored = this.admit(stayingRoute);
        this.tick(goneMirrored, goneRoute, NOW);
        this.tick(stayingMirrored, stayingRoute, NOW);
        this.publish(this.plan(goneMirrored, NOW));
        Plan late = this.publications.newPlan();
        goneMirrored.turn.dueAt(late);

        this.tick(stayingMirrored, stayingRoute, NOW + 1);
        this.mirrors.sweep(NOW + 1, NOW + 1);
        assertNull(this.mirrors.find(goneRoute.hopperPosition()));
        assertFalse(late.isCurrent());
        assertEquals(1, dirtIn(gone));

        this.tick(stayingMirrored, stayingRoute, NOW + 2);
        this.publish(this.plan(stayingMirrored, NOW + 2));
        this.tick(stayingMirrored, stayingRoute, NOW + 3);
        assertEquals(1, dirtIn(chest));

        // It can come back.
        MirroredHopper back = this.admit(goneRoute);
        this.tick(back, goneRoute, NOW + 4);
        this.publish(this.plan(back, NOW + 4));
        this.tick(back, goneRoute, NOW + 5);
        assertEquals(2, dirtIn(chest));
    }

    /** A feeder sees the replacement before the end of the tick retires the old hopper. */
    @Test
    void aReplacedHopperIsAlreadySomeoneElsesChestBeforeTheSweep() {
        HopperRoute route = route(0, new TestHopper(2), new SimpleContainer(27));
        MirroredHopper old = this.admit(route);
        this.tick(old, route, NOW);

        TestHopper above = new TestHopper(1);
        SimpleContainer replacement = new SimpleContainer(27);
        HopperRoute feeder = new HopperRoute(BlockPos.asLong(0, 2, 0), above, route.hopperPosition(),
                replacement, 0, null);
        MirroredHopper active = this.admit(feeder);
        this.tick(active, feeder, NOW + 1);
        assertNull(this.plan(old, NOW + 1));
        this.mirrors.sweep(NOW + 1, NOW + 1);

        assertEquals(PublishResult.APPLIED, this.publish(this.plan(active, NOW + 1)));
        this.tick(active, feeder, NOW + 2);
        assertEquals(1, dirtIn(replacement));
        assertEquals(0, dirtIn(above));
    }

    /** The server thread lets go of the hopper and all its containers while its last turn is at work. */
    @Test
    void turnThatIsReleasedBeforeItMovesPublishesNothing() {
        SimpleContainer above = new SimpleContainer(new ItemStack(Items.DIRT, 3));
        TestHopper hopper = new TestHopper(2);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = new HopperRoute(BlockPos.asLong(0, 1, 0), hopper, CHEST, chest,
                BlockPos.asLong(0, 2, 0), above);
        MirroredHopper released = this.admit(route);
        this.tick(released, route, NOW);
        Plan late = this.publications.newPlan();
        assertEquals(NOW, released.turn.dueAt(late));

        this.mirrors.sweep(NOW + 1, NOW + 1);
        assertNull(this.mirrors.find(route.hopperPosition()));

        // It goes on with what it was due with, both ways.
        assertTrue(released.turn.move(late, NOW));
        assertEquals(PublishResult.RETRY, this.publish(late));
        for (MirroredContainer container : released.containers) {
            assertFalse(container.slot.observe().isPresent());
        }
        assertFalse(released.turn.transferSlot().observe().isPresent());
        // One that begins only now finds that it is over.
        assertEquals(HopperTurn.WAITING, released.turn.dueAt(this.publications.newPlan()));
        assertEquals(3, dirtIn(above));
        assertEquals(2, dirtIn(hopper));
        assertEquals(0, dirtIn(chest));
    }

    /** The same, and by the time the turn goes on, others are at the keys: what was the hopper is a chest there. */
    @Test
    void turnThatIsReleasedLeavesItsSuccessorsAlone() {
        TestHopper hopper = new TestHopper(2);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = route(0, hopper, chest);
        MirroredHopper released = this.admit(route);
        this.tick(released, route, NOW);
        Plan late = this.publications.newPlan();
        assertEquals(NOW, released.turn.dueAt(late));
        Plan later = this.publications.newPlan();
        assertEquals(NOW, released.turn.dueAt(later));
        this.mirrors.sweep(NOW + 1, NOW + 1);

        TestHopper above = new TestHopper(1);
        SimpleContainer replacement = new SimpleContainer(27);
        HopperRoute aboveRoute = new HopperRoute(BlockPos.asLong(0, 2, 0), above, route.hopperPosition(), replacement,
                0, null);
        MirroredHopper aboveMirrored = this.admit(aboveRoute);
        this.tick(aboveMirrored, aboveRoute, NOW + 2);
        this.assertMovesNothing(released, late, aboveMirrored);
        this.mirrors.sweep(NOW + 3, NOW + 3);

        // The hopper itself comes back.
        MirroredHopper back = this.admit(route);
        this.tick(back, route, NOW + 4);
        assertNotSame(released.turn.turnSlot(), back.turn.turnSlot());
        assertNotSame(released.turn.transferSlot(), back.turn.transferSlot());
        this.assertMovesNothing(released, later, back);

        this.publish(this.plan(back, NOW + 4));
        this.tick(back, route, NOW + 5);
        assertEquals(1, dirtIn(hopper));
        assertEquals(1, dirtIn(chest));
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    /** Has the released hopper's turn go on with a plan in which it was due, while the successor is there. */
    private void assertMovesNothing(MirroredHopper released, Plan late, MirroredHopper successor) {
        List<Image<ContainerInventory>> before = new ArrayList<>();
        for (MirroredContainer container : successor.containers) {
            before.add(container.slot.observe());
        }

        assertTrue(released.turn.move(late, NOW));
        assertEquals(PublishResult.RETRY, this.publish(late));
        assertEquals(HopperTurn.WAITING, released.turn.dueAt(this.publications.newPlan()));

        for (int i = 0; i < before.size(); i++) {
            Slot<ContainerInventory> slot = successor.containers[i].slot;
            assertSame(before.get(i), slot.observe());
            assertSame(slot, this.publications.slots().slot(slot.key()));
        }
        assertFalse(successor.turn.transferSlot().observe().isPresent());
    }

    /** Vanilla's code lets an item fall into the hopper, which sets its cooldown. */
    @Test
    void cooldownThatVanillaSetsCounts() {
        TestHopper hopper = new TestHopper(1);
        SimpleContainer chest = new SimpleContainer(27);
        HopperRoute route = route(0, hopper, chest);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);
        hopper.setItem(1, new ItemStack(Items.DIRT, 1));
        hopper.vanadium$setCooldown(8);

        assertFalse(this.mirrors.isCoolingDown(mirrored, hopper, NOW + 1));
        this.tick(mirrored, route, NOW + 1);
        assertEquals(7, hopper.vanadium$cooldown());
        assertNull(this.plan(mirrored, NOW + 7));
        assertNotNull(this.plan(mirrored, NOW + 8));
    }

    /** The item that arrives moves on 7 ticks after it was sent, whether or not the next hopper still has to tick. */
    @Test
    void emptyHopperThatReceivesCoolsDown() {
        TestHopper sender = new TestHopper(1);
        TestHopper receiver = new TestHopper(0);
        HopperRoute route = route(0, sender, receiver);
        MirroredHopper mirrored = this.admit(route);
        this.tick(mirrored, route, NOW);
        this.publish(this.plan(mirrored, NOW));
        this.tick(mirrored, route, NOW + 1);

        // Vanilla takes one off in this tick.
        assertEquals(7, receiver.vanadium$cooldown());
        assertEquals(1, dirtIn(receiver));
    }

    /** The pool's own turns: nobody tells them when a cooldown is over. A player disturbs them now and then. */
    @Test
    void turnsEmptyCompetingHoppersByThemselves() {
        int dirtPerHopper = 20;
        SimpleContainer chest = new SimpleContainer(27);
        List<HopperRoute> routes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            routes.add(route(i, new TestHopper(dirtPerHopper), chest));
        }
        int total = routes.size() * dirtPerHopper;
        this.running.set(true);

        List<MirroredHopper> hoppers = new ArrayList<>();
        for (HopperRoute route : routes) {
            hoppers.add(this.admit(route));
        }
        long[] gameTime = {0};
        Threads.await(() -> {
            gameTime[0]++;
            ItemStack taken = gameTime[0] % DISTURBANCE_TICKS == 0 ? chest.removeItemNoUpdate(0) : ItemStack.EMPTY;
            int dirt = taken.getCount();
            for (int i = 0; i < hoppers.size(); i++) {
                this.tickWhenDue(hoppers.get(i), routes.get(i), gameTime[0]);
                dirt += dirtIn(routes.get(i).hopper());
            }
            assertEquals(total, dirt + dirtIn(chest));
            // Into a slot of its own if the hoppers have used the first one meanwhile.
            if (!taken.isEmpty()) {
                chest.addItem(taken);
            }
            this.mirrors.sweep(this.clock.slot(), gameTime[0]);
            return this.failure.get() != null || dirtIn(chest) == total;
        }, () -> "only " + dirtIn(chest) + " of " + total + " items have arrived");

        assertNull(this.failure.get());
        assertEquals(total, this.mirrors.installedTransfers());
    }

    private void tickWhenDue(MirroredHopper hopper, HopperRoute route, long gameTime) {
        long slot = this.clock.slot();
        if (this.mirrors.isCoolingDown(hopper, route.hopper(), slot)) {
            this.mirrors.countDown(hopper, slot, gameTime);
        } else {
            this.mirrors.exchange(hopper, route, slot, gameTime);
        }
    }
}
