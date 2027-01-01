package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slots;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class HopperTransferTest {
    private static final int HOPPER_SIZE = 5;
    private static final int CHEST_SIZE = 27;
    private static final long NOW = 100;

    private final InventoryFixture fixture = new InventoryFixture();
    private final Slots slots = this.fixture.publications.slots();
    private final Plan plan = this.fixture.publications.newPlan();

    /** Publishes the plan and clears it for the next turn. */
    private void apply() {
        assertEquals(PublishResult.APPLIED, this.fixture.publish(0, this.plan));
        this.plan.clear();
    }

    private HeldSlots dirt(int size, int count) {
        return HeldSlots.empty(size).with(0, this.fixture.stack(Items.DIRT, count));
    }

    private int dirtIn(ContainerFace container) {
        return InventoryFixture.count(this.fixture.contents(container).slots(), Items.DIRT);
    }

    @Test
    void oneItemMovesPerCooldown() {
        ContainerFace hopper = this.fixture.container(0, this.dirt(HOPPER_SIZE, 2), 0);
        ContainerFace chest = this.fixture.container(1, HeldSlots.empty(CHEST_SIZE), ContainerInventory.NO_HOPPER);
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW));
        assertEquals(2, this.dirtIn(hopper));
        this.apply();
        assertEquals(1, this.dirtIn(hopper));
        assertEquals(1, this.dirtIn(chest));
        assertEquals(8, this.fixture.contents(hopper).transferCooldown(NOW));

        assertEquals(HopperTransfer.Result.COOLING_DOWN,
                HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW + 7));
        this.apply();
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW + 8));
        this.apply();
        assertNull(this.fixture.contents(hopper).slots().get(0));
        assertEquals(2, this.dirtIn(chest));
        assertEquals(HopperTransfer.Result.NOTHING,
                HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW + 16));
    }

    @Test
    void onlyAnEmptyHopperWaitsForWhatItReceives() {
        ContainerFace first = this.fixture.container(0, this.dirt(HOPPER_SIZE, 2), 0);
        ContainerFace second = this.fixture.container(1, HeldSlots.empty(HOPPER_SIZE), 0);
        HopperTransfer.push(this.slots, this.plan, first, second, NOW);
        this.apply();
        assertEquals(NOW + 7, this.fixture.contents(second).transferAt());

        HopperTransfer.push(this.slots, this.plan, first, second, NOW + 8);
        this.apply();
        assertEquals(NOW + 7, this.fixture.contents(second).transferAt());
        assertEquals(2, this.dirtIn(second));
    }

    @Test
    void oneTurnPushesAndPulls() {
        ContainerFace above = this.fixture.container(0, this.dirt(CHEST_SIZE, 3), ContainerInventory.NO_HOPPER);
        ContainerFace hopper = this.fixture.container(1, this.dirt(HOPPER_SIZE, 1), 0);
        ContainerFace below = this.fixture.container(2, HeldSlots.empty(CHEST_SIZE), ContainerInventory.NO_HOPPER);
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.push(this.slots, this.plan, hopper, below, NOW));
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.pull(this.slots, this.plan, above, hopper, NOW));
        this.apply();
        assertEquals(2, this.dirtIn(above));
        assertEquals(1, this.dirtIn(hopper));
        assertEquals(1, this.dirtIn(below));
        assertEquals(NOW + 8, this.fixture.contents(hopper).transferAt());
    }

    @Test
    void otherComponentsAndOtherSlotsOfTheFaceStayApart() {
        ItemStack named = new ItemStack(Items.DIRT, 1);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("a"));
        HeldSlots mixed = HeldSlots.empty(HOPPER_SIZE).with(0, this.fixture.identities.hold(named))
                .with(1, this.fixture.stack(Items.DIRT, 1));
        ContainerFace hopper = this.fixture.container(0, mixed, 0);
        ContainerFace whole = this.fixture.container(1, this.dirt(3, 1), ContainerInventory.NO_HOPPER);
        ContainerFace firstSlot = new ContainerFace(whole.key(), whole.life(), 0);

        // The named one doesn't fit into the only slot of the face, so the plain one goes.
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.push(this.slots, this.plan, hopper, firstSlot, NOW));
        this.apply();
        assertEquals(2, this.fixture.contents(whole).slots().get(0).count());
        assertNull(this.fixture.contents(hopper).slots().get(1));
        assertEquals(HopperTransfer.Result.NOTHING,
                HopperTransfer.push(this.slots, this.plan, hopper, firstSlot, NOW + 8));
    }

    @Test
    void replacedContainerGetsNothing() {
        ContainerFace hopper = this.fixture.container(0, this.dirt(HOPPER_SIZE, 2), 0);
        ContainerFace chest = this.fixture.container(1, HeldSlots.empty(CHEST_SIZE), ContainerInventory.NO_HOPPER);
        HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW);
        ContainerFace replaced = this.fixture.container(1, HeldSlots.empty(CHEST_SIZE), ContainerInventory.NO_HOPPER);

        assertEquals(PublishResult.RETRY, this.fixture.publish(0, this.plan));
        this.plan.clear();
        assertEquals(HopperTransfer.Result.STALE, HopperTransfer.push(this.slots, this.plan, hopper, chest, NOW));
        this.plan.clear();
        this.fixture.retire(chest.key());
        assertEquals(HopperTransfer.Result.STALE, HopperTransfer.push(this.slots, this.plan, hopper, replaced, NOW));
        assertEquals(2, this.dirtIn(hopper));
    }

    @Test
    void transferNeedsAHopperAndTwoContainers() {
        ContainerFace hopper = this.fixture.container(0, this.dirt(HOPPER_SIZE, 2), 0);
        ContainerFace chest = this.fixture.container(1, this.dirt(CHEST_SIZE, 2), ContainerInventory.NO_HOPPER);
        assertThrows(IllegalArgumentException.class,
                () -> HopperTransfer.push(this.slots, this.plan, hopper, hopper, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> HopperTransfer.push(this.slots, this.plan, chest, hopper, NOW));
    }

    @Test
    void collectsWhatFitsOfADrop() {
        HeldSlots almostFull = this.fixture.full(HOPPER_SIZE).with(2, this.fixture.stack(Items.DIRT, 61));
        ContainerFace hopper = this.fixture.container(0, almostFull, 0);
        InventoryFixture.TestDrop drop = this.fixture.drop(this.fixture.stack(Items.DIRT, 5));
        long life = this.fixture.observe(drop.key).life();
        assertEquals(HopperTransfer.Result.MOVED, HopperTransfer.collect(this.slots, this.plan, hopper, drop.key, life,
                drop.touch(), NOW));
        this.apply();
        assertEquals(64, this.dirtIn(hopper));
        assertEquals(2, drop.count());

        ContainerFace empty = this.fixture.container(1, HeldSlots.empty(HOPPER_SIZE), 0);
        assertEquals(HopperTransfer.Result.MOVED_WHOLE_DROP, HopperTransfer.collect(this.slots, this.plan, empty,
                drop.key, life, drop.touch(), NOW));
        this.apply();
        assertEquals(2, this.dirtIn(empty));
        assertEquals(life, this.fixture.observe(drop.key).life());
        assertEquals(0, drop.count());
    }
}
