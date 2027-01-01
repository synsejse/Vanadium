package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.SaveCuts;
import com.synsenetwork.vanadium.publication.Slots;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Several workers want the same items. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class InventoryRaceTest {
    private static final long WAIT_SECONDS = 10;
    private static final int HOPPER_SIZE = 5;

    /** A thread for each, however few processors the machine has. */
    private static final Executor WORKERS = task -> Thread.ofPlatform().daemon().start(task);

    private final InventoryFixture fixture = new InventoryFixture();
    private final Slots slots = this.fixture.publications.slots();

    /** Each has room for a part, and both have planned with all five before either publishes. */
    @Test
    void playerAndHopperShareADrop() throws Exception {
        for (int round = 0; round < 200; round++) {
            InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.playerSlotsWithDirt(0, 61));
            ContainerFace hopper = this.fixture.container(round,
                    this.fixture.full(HOPPER_SIZE).with(2, this.fixture.stack(Items.DIRT, 60)), 0);
            InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
            PickupInput input = player.touch(1, drop);
            CyclicBarrier bothPlanned = new CyclicBarrier(2);

            CompletableFuture<PublishResult> pickup = CompletableFuture.supplyAsync(() -> {
                Plan plan = this.fixture.publications.newPlan();
                player.stage(plan, input, drop, 0);
                await(bothPlanned);
                return this.fixture.publish(0, plan);
            }, WORKERS);
            CompletableFuture<PublishResult> collecting = CompletableFuture.supplyAsync(() -> {
                Plan plan = this.fixture.publications.newPlan();
                this.collect(plan, hopper, input, drop);
                await(bothPlanned);
                return this.fixture.publish(1, plan);
            }, WORKERS);
            PublishResult pickedUp = pickup.get(WAIT_SECONDS, TimeUnit.SECONDS);
            PublishResult collected = collecting.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertNotEquals(pickedUp, collected);

            // The loser plans again from the remainder.
            Plan plan = this.fixture.publications.newPlan();
            if (pickedUp == PublishResult.RETRY) {
                assertEquals(1, drop.count());
                assertEquals(1, player.stage(plan, input, drop, 0).receipt().moved().count());
            } else {
                assertEquals(2, drop.count());
                assertEquals(HopperTransfer.Result.MOVED_WHOLE_DROP, this.collect(plan, hopper, input, drop));
            }
            assertEquals(PublishResult.APPLIED, this.fixture.publish(2, plan));
            assertEquals(0, drop.count());
            assertEquals(61 + 60 + 5, InventoryFixture.count(player.slots(), Items.DIRT)
                    + InventoryFixture.count(this.fixture.contents(hopper).slots(), Items.DIRT));
        }
    }

    private HopperTransfer.Result collect(Plan plan, ContainerFace hopper, PickupInput input,
                                          InventoryFixture.TestDrop drop) {
        return HopperTransfer.collect(this.slots, plan, hopper, drop.key, input.dropLife(), drop.touch(), 0);
    }

    /** The same input on two workers is settled by one of them, and the other finds the receipt. */
    @Test
    void sameInputOnTwoWorkersCountsOnce() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        PickupInput input = player.touch(1, drop);
        Plan first = this.fixture.publications.newPlan();
        Plan second = this.fixture.publications.newPlan();
        StagedPickup staged = player.stage(first, input, drop, 0);
        player.stage(second, input, drop, 0);
        assertEquals(PublishResult.APPLIED, this.fixture.publish(0, first));
        assertEquals(PublishResult.RETRY, this.fixture.publish(1, second));

        second.clear();
        StagedPickup repeated = player.stage(second, input, drop, 0);
        assertEquals(new StagedPickup(StagedPickup.State.REPEATED, staged.receipt()), repeated);
        assertEquals(PublishResult.APPLIED, this.fixture.publish(1, second));
        assertEquals(5, InventoryFixture.count(player.slots(), Items.DIRT));
    }

    /**
     * Two hoppers push into each other and a player throws a stack and picks it up again, while the world is saved.
     * No save has an item twice or not at all.
     */
    @Test
    void everySaveHasAllItems() throws Exception {
        HeldSlots dirt = HeldSlots.empty(HOPPER_SIZE).with(0, this.fixture.stack(Items.DIRT, 64));
        ContainerFace left = this.fixture.container(0, dirt, 0);
        ContainerFace right = this.fixture.container(1, dirt, 0);
        HeldStack thrown = this.fixture.stack(Items.DIRT, 5);
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop drop = this.fixture.drop(thrown);

        AtomicBoolean stopping = new AtomicBoolean();
        AtomicLong gameTime = new AtomicLong();
        AtomicLong pushed = new AtomicLong();
        AtomicLong pickedUp = new AtomicLong();
        CompletableFuture<?>[] running = {
                CompletableFuture.runAsync(() -> this.pushUntil(stopping, 0, left, right, gameTime, pushed), WORKERS),
                CompletableFuture.runAsync(() -> this.pushUntil(stopping, 1, right, left, gameTime, pushed), WORKERS),
                CompletableFuture.runAsync(() -> this.throwUntil(stopping, player, drop, thrown, pickedUp), WORKERS)
        };
        CompletableFuture<Object> first = CompletableFuture.anyOf(running);
        try {
            int cuts = 0;
            while (cuts < 50 || pushed.get() < 100 || pickedUp.get() < 100) {
                assertEquals(64 + 64 + 5, this.dirtInNextCut());
                // None ends by itself: then this throws what it failed with.
                first.getNow(null);
                cuts++;
            }
        } finally {
            stopping.set(true);
        }
        CompletableFuture.allOf(running).get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(64 + 64 + 5, this.dirtInNextCut());
    }

    private void pushUntil(AtomicBoolean stopping, int worker, ContainerFace from, ContainerFace to,
                           AtomicLong gameTime, AtomicLong pushed) {
        Plan plan = this.fixture.publications.newPlan();
        while (!stopping.get()) {
            plan.clear();
            long now = gameTime.addAndGet(HopperTransfer.COOLDOWN);
            if (HopperTransfer.push(this.slots, plan, from, to, now) == HopperTransfer.Result.MOVED
                    && this.fixture.publish(worker, plan) == PublishResult.APPLIED) {
                pushed.incrementAndGet();
            }
        }
    }

    private void throwUntil(AtomicBoolean stopping, InventoryFixture.TestPlayer player, InventoryFixture.TestDrop drop,
                            HeldStack thrown, AtomicLong pickedUp) {
        Plan plan = this.fixture.publications.newPlan();
        long sequence = 1;
        while (!stopping.get()) {
            PickupInput input = player.touch(sequence, drop);
            do {
                plan.clear();
                // The body stays where it is: only its stack comes and goes here.
                StagedPickup staged = Pickup.stage(this.slots, plan, input, player.asPickupPlayer(false), drop.touch(),
                        0);
                assertEquals(PickupReceipt.Result.TAKEN, staged.receipt().result());
            } while (this.fixture.publish(2, plan) == PublishResult.RETRY);
            sequence++;
            pickedUp.incrementAndGet();

            do {
                plan.clear();
                Image<PlayerInventory> inventory = plan.require(this.slots.slot(player.inventory));
                plan.update(inventory, inventory.value().withSlots(this.fixture.emptyPlayerSlots()));
                plan.create(plan.require(this.slots.slot(drop.key)), new DroppedStack(thrown, 0, null));
            } while (this.fixture.publish(2, plan) == PublishResult.RETRY);
        }
    }

    private int dirtInNextCut() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        SaveCuts.Cut cut = this.fixture.publications.saves().begin(0, _ -> drained.countDown());
        assertTrue(drained.await(WAIT_SECONDS, TimeUnit.SECONDS), "a publisher kept the save waiting");
        cut.seal();

        int count = 0;
        for (Image<?> image : cut.world()) {
            count += switch (image.value()) {
                case PlayerInventory inventory -> InventoryFixture.count(inventory.slots(), Items.DIRT);
                case ContainerInventory container -> InventoryFixture.count(container.slots(), Items.DIRT);
                case DroppedStack dropped -> dropped.stack().count();
                default -> throw new AssertionError("not an inventory: " + image);
            };
        }
        cut.finish(Set.of());
        return count;
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("not both workers have planned", e);
        }
    }
}
