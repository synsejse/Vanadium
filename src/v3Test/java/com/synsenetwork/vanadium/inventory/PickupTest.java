package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

final class PickupTest {
    private static final AABB AT_FEET = new AABB(0, 0, 0, 0.25, 0.25, 0.25);

    private final InventoryFixture fixture = new InventoryFixture();

    /** Stages and publishes one input that nobody else gets in the way of. */
    private StagedPickup settle(InventoryFixture.TestPlayer player, PickupInput input, InventoryFixture.TestDrop drop,
                                long gameTime) {
        Plan plan = this.fixture.publications.newPlan();
        StagedPickup staged = player.stage(plan, input, drop, gameTime);
        assertEquals(PublishResult.APPLIED, this.fixture.publish(0, plan));
        return staged;
    }

    @Test
    void oneOfFiveFitsAndTheInputIsSettledOnce() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.playerSlotsWithDirt(7, 63));
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        PickupInput input = player.touch(1, drop);
        long life = this.fixture.observe(drop.key).life();

        StagedPickup staged = this.settle(player, input, drop, 0);
        assertEquals(PickupReceipt.Result.PARTLY_TAKEN, staged.receipt().result());
        assertEquals(1, staged.receipt().moved().count());
        assertFalse(staged.removesDrop());
        assertEquals(64, player.slots().get(7).count());
        assertEquals(4, drop.count());
        assertEquals(life, this.fixture.observe(drop.key).life());

        // Room comes up before the same input arrives again: it gets its answer and nothing else.
        Image<PlayerInventory> before = this.fixture.create(player.inventory,
                new PlayerInventory(this.fixture.emptyPlayerSlots(), 0));
        StagedPickup repeated = this.settle(player, input, drop, 0);
        assertEquals(StagedPickup.State.REPEATED, repeated.state());
        assertSame(staged.receipt(), repeated.receipt());
        assertSame(before, this.fixture.observe(player.inventory));
        assertEquals(4, drop.count());
    }

    @Test
    void stagingChangesNothingYet() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        StagedPickup staged = player.stage(this.fixture.publications.newPlan(), player.touch(1, drop), drop, 0);
        assertEquals(StagedPickup.State.STAGED, staged.state());
        assertEquals(5, drop.count());
        assertEquals(0, InventoryFixture.count(player.slots(), Items.DIRT));
    }

    @Test
    void handsAreFilledFirstAndTheOffhandIsNoFreeSlot() {
        HeldSlots slots = this.fixture.full(43).with(0, this.fixture.stack(Items.DIRT, 63))
                .with(3, this.fixture.stack(Items.DIRT, 63)).with(8, this.fixture.stack(Items.DIRT, 63))
                .with(20, null).with(Inventory.SLOT_OFFHAND, this.fixture.stack(Items.DIRT, 63));
        PlayerInventory inventory = new PlayerInventory(slots, 8);

        HeldSlots two = inventory.insert(this.fixture.stack(Items.DIRT, 2)).slots();
        assertEquals(64, two.get(8).count());
        assertEquals(64, two.get(Inventory.SLOT_OFFHAND).count());
        assertEquals(63, two.get(0).count());

        HeldSlots six = inventory.insert(this.fixture.stack(Items.DIRT, 6)).slots();
        assertEquals(64, six.get(0).count());
        assertEquals(64, six.get(3).count());
        assertEquals(2, six.get(20).count());

        PlayerInventory emptyOffhand = new PlayerInventory(this.fixture.full(43).with(Inventory.SLOT_OFFHAND, null), 0);
        assertEquals(0, emptyOffhand.insert(this.fixture.stack(Items.DIRT, 1)).moved());
    }

    @Test
    void damagedToolTakesAnEmptySlot() {
        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.setDamageValue(5);
        HeldStack held = this.fixture.identities.hold(sword);
        PlayerInventory inventory = new PlayerInventory(this.fixture.emptyPlayerSlots().with(0, held), 0);
        HeldSlots slots = inventory.insert(held).slots();
        assertEquals(held, slots.get(0));
        assertEquals(held, slots.get(1));
    }

    @Test
    void takenDropLeavesItsLifeBehind() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        long life = this.fixture.observe(drop.key).life();
        PickupInput late = player.touch(2, drop);

        assertEquals(PickupReceipt.Result.TAKEN,
                this.settle(player, player.touch(1, drop), drop, 0).receipt().result());
        Image<DroppedStack> taken = this.fixture.observe(drop.key);
        assertNull(taken.value());
        assertEquals(life, taken.life());
        assertFalse(this.fixture.observe(drop.body).isPresent());

        // Another drop at the same key is not the one that the late input was for.
        this.fixture.create(drop.key, new DroppedStack(this.fixture.stack(Items.DIRT, 9), 0, null));
        assertEquals(PickupReceipt.Result.GONE, this.settle(player, late, drop, 0).receipt().result());
        assertEquals(9, drop.count());
        assertEquals(5, InventoryFixture.count(player.slots(), Items.DIRT));
    }

    @Test
    void delayOwnerAndDistanceAreChecked() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        HeldStack stack = this.fixture.stack(Items.DIRT, 1);
        InventoryFixture.TestDrop delayed = this.fixture.drop(new DroppedStack(stack, 10, null), AT_FEET);
        InventoryFixture.TestDrop owned = this.fixture.drop(new DroppedStack(stack, 0, UUID.randomUUID()), AT_FEET);
        InventoryFixture.TestDrop far = this.fixture.drop(new DroppedStack(stack, 0, null), AT_FEET.move(5, 0, 0));
        InventoryFixture.TestDrop own = this.fixture.drop(new DroppedStack(stack, 0, player.id), AT_FEET);

        PickupReceipt.Result notAllowed = PickupReceipt.Result.NOT_ALLOWED;
        assertEquals(notAllowed, this.settle(player, player.touch(1, delayed), delayed, 9).receipt().result());
        assertEquals(notAllowed, this.settle(player, player.touch(2, owned), owned, 9).receipt().result());
        assertEquals(notAllowed, this.settle(player, player.touch(3, far), far, 9).receipt().result());
        assertEquals(0, InventoryFixture.count(player.slots(), Items.DIRT));

        PickupReceipt.Result taken = PickupReceipt.Result.TAKEN;
        assertEquals(taken, this.settle(player, player.touch(4, delayed), delayed, 10).receipt().result());
        assertEquals(taken, this.settle(player, player.touch(5, own), own, 10).receipt().result());
    }

    @Test
    void fullInventoryOnlySwallowsInCreativeMode() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.full(43));
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        assertEquals(PickupReceipt.Result.NO_ROOM,
                this.settle(player, player.touch(1, drop), drop, 0).receipt().result());
        assertEquals(5, drop.count());

        Plan plan = this.fixture.publications.newPlan();
        StagedPickup staged = player.stage(plan, player.touch(2, drop), drop, 0, true);
        assertEquals(PublishResult.APPLIED, this.fixture.publish(0, plan));
        assertEquals(PickupReceipt.Result.TAKEN, staged.receipt().result());
        assertEquals(0, drop.count());
    }

    @Test
    void inputOfAnEndedLifeTakesNothing() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop first = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        InventoryFixture.TestDrop second = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        PickupInput settled = player.touch(1, first);
        PickupReceipt receipt = this.settle(player, settled, first, 0).receipt();
        PickupInput open = player.touch(2, second);
        Plan planned = this.fixture.publications.newPlan();
        player.stage(planned, open, second, 0);

        player.spawn(this.fixture.emptyPlayerSlots());
        assertEquals(PublishResult.RETRY, this.fixture.publish(0, planned));
        assertEquals(StagedPickup.State.STALE, this.settle(player, open, second, 0).state());
        assertEquals(5, second.count());

        // What was settled before the death still has its answer, and the next life counts from 1.
        assertSame(receipt, this.settle(player, settled, first, 0).receipt());
        assertEquals(StagedPickup.State.STAGED, this.settle(player, player.touch(1, second), second, 0).state());
        assertEquals(5, InventoryFixture.count(player.slots(), Items.DIRT));
    }

    @Test
    void inputOfAnotherRouteTakesNothing() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        PickupInput input = player.touch(1, drop);
        player.changeRoute();
        assertEquals(StagedPickup.State.STALE, this.settle(player, input, drop, 0).state());
        assertEquals(5, drop.count());
    }

    @Test
    void inputsAreSettledInOrderAndOldAnswersAreDropped() {
        InventoryFixture.TestPlayer player = this.fixture.player(this.fixture.emptyPlayerSlots());
        InventoryFixture.TestDrop gone = this.fixture.drop(this.fixture.stack(Items.DIRT, 1));
        assertEquals(StagedPickup.State.EARLY, this.settle(player, player.touch(2, gone), gone, 0).state());
        assertEquals(1, gone.count());

        PickupInput first = player.touch(1, gone);
        this.settle(player, first, gone, 0);
        for (int i = 2; i <= PickupReceipts.RETAINED + 1; i++) {
            assertEquals(StagedPickup.State.STAGED, this.settle(player, player.touch(i, gone), gone, 0).state());
        }
        StagedPickup repeated = this.settle(player, first, gone, 0);
        assertEquals(StagedPickup.State.REPEATED, repeated.state());
        assertNull(repeated.receipt());
        assertEquals(1, InventoryFixture.count(player.slots(), Items.DIRT));
    }
}
