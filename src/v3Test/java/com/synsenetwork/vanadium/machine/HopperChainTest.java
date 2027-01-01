package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.live.Threads;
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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hoppers that pass items on to each other while the server thread does nothing, and what it makes of that afterwards.
 * In the chain, the first hopper pulls from a barrel and pushes into the second, which pushes into a chest. Most tests
 * take the turns themselves, one after the other.
 */
@Timeout(60)
final class HopperChainTest {
    private static final int WORKERS = 2;
    /** The publishers after the workers'. */
    private static final int HOST = WORKERS;
    private static final int TEST_WORKER = WORKERS + 1;

    private static final long NOW = 100;
    private static final int CHAIN_ITEMS = 3;

    /** The first hopper pulls once before it can push. */
    private static final int CHAIN_TRANSFERS = 2 * CHAIN_ITEMS + 1;
    /** From the first transfer of {@link #runChain} to the last. */
    private static final int CHAIN_SLOTS = 31;

    private static final long BARREL = BlockPos.asLong(0, 2, 0);
    private static final long FIRST = BlockPos.asLong(0, 1, 0);
    private static final long SECOND = BlockPos.asLong(1, 1, 0);
    private static final long CHEST = BlockPos.asLong(1, 0, 0);
    private static final long BELOW_FIRST = BlockPos.asLong(0, 0, 0);
    private static final long OTHER_CHEST = BlockPos.asLong(0, 0, 1);

    private final Publications publications = new Publications(WORKERS + 2, 8, 16);
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final TurnClock clock = new TurnClock(0, 1_000_000);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1,
            (handle, thrown) -> this.failure.compareAndSet(null, thrown));
    /** By packed hopper position, as the level would find them. */
    private final Long2ObjectOpenHashMap<HopperRoute> routes = new Long2ObjectOpenHashMap<>();
    private final HopperMirrors mirrors = new HopperMirrors(0, this.publications, this.publications.publisher(HOST),
            this.pool, this.clock, _ -> this.running.get(), this.routes::get);

    private final SimpleContainer barrel = new SimpleContainer(27);
    private final TestHopper first = new TestHopper(0);
    private final TestHopper second = new TestHopper(0);
    private final SimpleContainer chest = new SimpleContainer(27);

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

    private MirroredHopper admit(HopperRoute route) {
        this.routes.put(route.hopperPosition(), route);
        return Objects.requireNonNull(this.mirrors.admit(route));
    }

    private MirroredHopper admitFirst() {
        return this.admit(new HopperRoute(FIRST, this.first, SECOND, this.second, BARREL, this.barrel));
    }

    private MirroredHopper admitSecond() {
        return this.admit(new HopperRoute(SECOND, this.second, CHEST, this.chest, 0, null));
    }

    private void tick(MirroredHopper hopper, long time) {
        this.mirrors.exchange(hopper, this.routes.get(hopper.hopper().position()), time, time);
    }

    private @Nullable Plan plan(MirroredHopper hopper, long slot) {
        Plan plan = this.publications.newPlan();
        return hopper.turn.dueAt(plan) <= slot && hopper.turn.move(plan, slot) ? plan : null;
    }

    /** A turn of the hopper, which has to move something. */
    private void move(MirroredHopper hopper, long slot) {
        Plan plan = this.plan(hopper, slot);
        assertNotNull(plan, "the hopper's turn moves nothing");
        assertEquals(PublishResult.APPLIED, this.publications.publisher(TEST_WORKER).publish(plan));
    }

    /** All turns that bring {@link #CHAIN_ITEMS} from the barrel to the chest, without the server thread. */
    private void runChain(MirroredHopper firstHopper, MirroredHopper secondHopper, long start) {
        this.move(firstHopper, start);
        assertNull(this.plan(firstHopper, start + 7));
        this.move(firstHopper, start + 8);
        assertNull(this.plan(secondHopper, start + 14));
        this.move(secondHopper, start + 15);
        this.move(firstHopper, start + 16);
        this.move(secondHopper, start + 23);
        this.move(firstHopper, start + 24);
        this.move(secondHopper, start + CHAIN_SLOTS);
        assertNull(this.plan(firstHopper, start + CHAIN_SLOTS + 1));
    }

    private static int dirtIn(Container container) {
        return container.countItem(Items.DIRT);
    }

    private static int publishedIn(MirroredContainer container) {
        ContainerInventory inventory = Objects.requireNonNull(container.shared.slot.observe().value());
        int count = 0;
        for (int i = 0; i < inventory.slots().size(); i++) {
            HeldStack stack = inventory.slots().get(i);
            count += stack == null ? 0 : stack.count();
        }
        return count;
    }

    private void checkLive(int barrel, int first, int second, int chest) {
        assertEquals(List.of(barrel, first, second, chest),
                List.of(dirtIn(this.barrel), dirtIn(this.first), dirtIn(this.second), dirtIn(this.chest)));
    }

    /** The last hopper's tick alone brings everything that came before its own transfers. */
    private void checkChainIsInstalledAtOnce(long start) {
        this.barrel.setItem(0, new ItemStack(Items.DIRT, CHAIN_ITEMS));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.tick(firstHopper, start);
        this.tick(secondHopper, start);
        this.runChain(firstHopper, secondHopper, start);
        this.checkLive(CHAIN_ITEMS, 0, 0, 0);

        long end = start + CHAIN_SLOTS;
        this.tick(secondHopper, end);
        this.checkLive(0, 0, 0, CHAIN_ITEMS);
        assertEquals(CHAIN_TRANSFERS, this.mirrors.installedTransfers());
        assertEquals(8, this.second.vanadium$cooldown());
        // One of these goes in the tick that the first hopper still has to come.
        assertEquals(2, this.first.vanadium$cooldown());
        assertFalse(firstHopper.turn.transferSlot().observe().isPresent());
        assertFalse(secondHopper.turn.transferSlot().observe().isPresent());

        this.tick(firstHopper, end);
        this.tick(secondHopper, end + 1);
        this.checkLive(0, 0, 0, CHAIN_ITEMS);
        assertEquals(CHAIN_TRANSFERS, this.mirrors.installedTransfers());
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    @Test
    void chainGoesOnWithoutTheServerThread() {
        this.checkChainIsInstalledAtOnce(NOW);
    }

    @Test
    void slotsBelowZeroCountTheSame() {
        this.checkChainIsInstalledAtOnce(-CHAIN_SLOTS / 2);
    }

    /** One hopper pushes its items away while the one under it pulls them out. */
    @Test
    void hoppersShareASource() {
        TestHopper upper = new TestHopper(4);
        TestHopper lower = new TestHopper(0);
        SimpleContainer otherChest = new SimpleContainer(27);
        MirroredHopper upperHopper = this.admit(new HopperRoute(FIRST, upper, CHEST, this.chest, 0, null));
        MirroredHopper lowerHopper =
                this.admit(new HopperRoute(BELOW_FIRST, lower, OTHER_CHEST, otherChest, FIRST, upper));
        this.tick(upperHopper, NOW);
        this.tick(lowerHopper, NOW);

        Plan late = this.plan(lowerHopper, NOW);
        assertNotNull(late);
        this.move(upperHopper, NOW);
        assertEquals(PublishResult.RETRY, this.publications.publisher(TEST_WORKER).publish(late));
        this.move(lowerHopper, NOW);
        this.move(lowerHopper, NOW + 8);
        this.move(upperHopper, NOW + 8);
        this.move(lowerHopper, NOW + 16);
        assertNull(this.plan(upperHopper, NOW + 16));
        assertEquals(4, dirtIn(upper));

        this.tick(lowerHopper, NOW + 16);
        this.tick(upperHopper, NOW + 16);
        assertEquals(0, dirtIn(upper) + dirtIn(lower));
        assertEquals(2, dirtIn(this.chest));
        assertEquals(2, dirtIn(otherChest));
        assertEquals(5, this.mirrors.installedTransfers());
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    /** A player has taken one of the items that the whole chain counted on. */
    @Test
    void changedSourceRefusesAllThatCameFromIt() {
        this.barrel.setItem(0, new ItemStack(Items.DIRT, CHAIN_ITEMS));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.tick(firstHopper, NOW);
        this.tick(secondHopper, NOW);
        this.runChain(firstHopper, secondHopper, NOW);
        this.barrel.removeItem(0, 1);

        long later = NOW + CHAIN_SLOTS;
        this.tick(secondHopper, later);
        this.tick(firstHopper, later);
        this.checkLive(CHAIN_ITEMS - 1, 0, 0, 0);
        assertEquals(0, this.mirrors.installedTransfers());
        assertEquals(CHAIN_TRANSFERS, this.mirrors.refusedTransfers());

        // The turns go on from what is there.
        this.move(firstHopper, later);
        this.move(firstHopper, later + 8);
        this.move(secondHopper, later + 15);
        this.tick(secondHopper, later + 15);
        this.checkLive(0, 1, 0, 1);
    }

    /** What doesn't depend on the changed container stays. */
    @Test
    void changedDestinationKeepsWhatCameBefore() {
        this.barrel.setItem(0, new ItemStack(Items.DIRT, CHAIN_ITEMS));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.tick(firstHopper, NOW);
        this.tick(secondHopper, NOW);
        this.move(firstHopper, NOW);
        this.move(firstHopper, NOW + 8);
        this.move(secondHopper, NOW + 15);
        this.chest.setItem(5, new ItemStack(Items.DIRT, 10));

        this.tick(secondHopper, NOW + 15);
        this.checkLive(1, 1, 1, 10);
        assertEquals(2, this.mirrors.installedTransfers());
        assertEquals(1, this.mirrors.refusedTransfers());
    }

    /** Redstone stops the first hopper: what it has moved didn't happen, nor what the second made of that. */
    @Test
    void hopperThatMayNotMoveHoldsTheOthersBack() {
        this.barrel.setItem(0, new ItemStack(Items.DIRT, CHAIN_ITEMS));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.tick(firstHopper, NOW);
        this.tick(secondHopper, NOW);
        this.runChain(firstHopper, secondHopper, NOW);
        this.routes.remove(FIRST);

        long later = NOW + CHAIN_SLOTS;
        this.tick(secondHopper, later);
        this.checkLive(CHAIN_ITEMS, 0, 0, 0);
        this.mirrors.sweep(later, later);
        assertNull(this.mirrors.find(FIRST));
        this.tick(secondHopper, later + 1);
        this.checkLive(CHAIN_ITEMS, 0, 0, 0);
        assertEquals(0, this.mirrors.installedTransfers());
        assertEquals(CHAIN_TRANSFERS, this.mirrors.refusedTransfers());
        assertFalse(secondHopper.turn.transferSlot().observe().isPresent());
    }

    /** A hopper without room for another transfer waits for the server thread. Its neighbour doesn't. */
    @Test
    void hopperPausesWithTooManyTransfers() {
        TestHopper full = new TestHopper(CompletedTransfers.MAX + 1);
        TestHopper free = new TestHopper(1);
        MirroredHopper fullHopper = this.admit(new HopperRoute(FIRST, full, BELOW_FIRST, this.barrel, 0, null));
        MirroredHopper freeHopper = this.admit(new HopperRoute(SECOND, free, CHEST, this.chest, 0, null));
        this.tick(fullHopper, NOW);
        this.tick(freeHopper, NOW);
        for (int i = 0; i < CompletedTransfers.MAX; i++) {
            this.move(fullHopper, NOW + 8L * i);
        }

        long later = NOW + 8L * CompletedTransfers.MAX;
        assertNull(this.plan(fullHopper, later));
        this.move(freeHopper, later);
        this.tick(freeHopper, later);
        assertEquals(1, dirtIn(this.chest));
        assertEquals(0, this.mirrors.pausedHoppers());

        this.tick(fullHopper, later);
        assertEquals(CompletedTransfers.MAX, dirtIn(this.barrel));
        assertEquals(1, this.mirrors.pausedHoppers());
        this.move(fullHopper, later);
        this.tick(fullHopper, later + 1);
        assertEquals(CompletedTransfers.MAX + 1, dirtIn(this.barrel));
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    @Test
    void itemsKeepTheirComponentsOnTheWay() {
        ItemStack named = new ItemStack(Items.DIRT, 1);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("a"));
        this.barrel.setItem(0, named);
        this.barrel.setItem(1, new ItemStack(Items.DIRT, CHAIN_ITEMS - 1));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.tick(firstHopper, NOW);
        this.tick(secondHopper, NOW);
        this.runChain(firstHopper, secondHopper, NOW);
        this.tick(firstHopper, NOW + CHAIN_SLOTS);
        this.tick(secondHopper, NOW + CHAIN_SLOTS);

        assertTrue(this.chest.getItem(0).has(DataComponents.CUSTOM_NAME));
        assertEquals(1, this.chest.getItem(0).getCount());
        assertFalse(this.chest.getItem(1).has(DataComponents.CUSTOM_NAME));
        assertEquals(CHAIN_ITEMS - 1, this.chest.getItem(1).getCount());
    }

    /** The pool's own turns have to wake each other: the server thread does nothing until the last item is there. */
    @Test
    void turnsWakeEachOther() {
        this.barrel.setItem(0, new ItemStack(Items.DIRT, CHAIN_ITEMS));
        MirroredHopper firstHopper = this.admitFirst();
        MirroredHopper secondHopper = this.admitSecond();
        this.running.set(true);
        this.tick(firstHopper, this.clock.slot());
        this.tick(secondHopper, this.clock.slot());

        Threads.await(() -> this.failure.get() != null || this.mirrors.completedTransfers() == CHAIN_TRANSFERS,
                () -> "only " + this.mirrors.completedTransfers() + " transfers without the server thread");
        assertNull(this.failure.get());
        assertEquals(CHAIN_ITEMS, publishedIn(secondHopper.containers[1]));
        this.checkLive(CHAIN_ITEMS, 0, 0, 0);

        this.tick(secondHopper, this.clock.slot());
        this.checkLive(0, 0, 0, CHAIN_ITEMS);
        assertEquals(0, this.mirrors.refusedTransfers());
    }

    /** The server thread comes late every time, and a player carries items back. No tick changes the total. */
    @Test
    void lateTicksAndPlayersKeepTheTotal() {
        int total = 20;
        int lateSlots = 20;
        int wantedTransfers = 200;
        this.barrel.setItem(0, new ItemStack(Items.DIRT, total));
        TestHopper below = new TestHopper(0);
        SimpleContainer otherChest = new SimpleContainer(27);
        List<Container> containers = List.of(this.barrel, this.first, this.second, this.chest, below, otherChest);
        List<MirroredHopper> hoppers = List.of(this.admitFirst(), this.admitSecond(),
                this.admit(new HopperRoute(BELOW_FIRST, below, OTHER_CHEST, otherChest, FIRST, this.first)));
        this.running.set(true);

        long[] ticks = {0};
        long[] nextSlot = {0};
        Threads.await(() -> {
            long slot = this.clock.slot();
            if (slot < nextSlot[0]) {
                return this.failure.get() != null;
            }
            nextSlot[0] = slot + lateSlots;
            ticks[0]++;

            for (MirroredHopper hopper : hoppers) {
                Container live = hopper.hopper().live();
                if (this.mirrors.isCoolingDown(hopper, live, slot)) {
                    this.mirrors.countDown(hopper, slot, ticks[0]);
                } else {
                    this.mirrors.exchange(hopper, this.routes.get(hopper.hopper().position()), slot, ticks[0]);
                }
                assertEquals(total, containers.stream().mapToInt(HopperChainTest::dirtIn).sum());
            }
            this.mirrors.sweep(slot, ticks[0]);
            if (ticks[0] % 3 == 0) {
                this.barrel.addItem(this.chest.removeItemNoUpdate(0));
                this.barrel.addItem(otherChest.removeItemNoUpdate(0));
            }
            return this.mirrors.installedTransfers() >= wantedTransfers;
        }, () -> "only " + this.mirrors.installedTransfers() + " transfers were installed");
        assertNull(this.failure.get());
    }
}
