package com.synsenetwork.vanadium.inventory;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ItemIdentitiesTest {
    private final InventoryFixture fixture = new InventoryFixture();

    private static ItemStack named(String name, int count) {
        ItemStack stack = new ItemStack(Items.DIRT, count);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    @Test
    void sameComponentsHaveOneIdentity() {
        HeldStack first = this.fixture.identities.hold(named("a", 3));
        assertSame(first.item(), this.fixture.identities.hold(named("a", 40)).item());
        assertNotSame(first.item(), this.fixture.identities.hold(named("b", 3)).item());
        assertNotSame(first.item(), this.fixture.stack(Items.DIRT, 3).item());
        assertNull(this.fixture.identities.hold(ItemStack.EMPTY));
    }

    @Test
    void vanillasStackAndTheHeldOneDoNotShareChanges() {
        ItemStack original = named("a", 3);
        HeldStack held = this.fixture.identities.hold(original);
        original.set(DataComponents.CUSTOM_NAME, Component.literal("b"));
        original.setCount(1);

        ItemStack copy = held.toItemStack();
        assertTrue(ItemStack.matches(named("a", 3), copy));
        copy.set(DataComponents.CUSTOM_NAME, Component.literal("c"));
        copy.setCount(2);
        assertTrue(ItemStack.matches(named("a", 3), held.toItemStack()));
    }

    @Test
    void containerComesBackWithItsComponents() {
        SimpleContainer container = new SimpleContainer(3);
        container.setItem(0, named("a", 7));
        container.setItem(2, new ItemStack(Items.DIAMOND_SWORD));
        HeldSlots held = HeldSlots.of(container, this.fixture.identities);

        SimpleContainer restored = new SimpleContainer(3);
        restored.setItem(1, new ItemStack(Items.DIRT));
        held.writeTo(restored);
        for (int i = 0; i < 3; i++) {
            assertTrue(ItemStack.matches(container.getItem(i), restored.getItem(i)));
        }
    }

    @Test
    void pickupDelayComesBackAsVanillaCountsIt() {
        HeldStack stack = this.fixture.stack(Items.DIRT, 1);
        DroppedStack dropped = new DroppedStack(stack, DroppedStack.pickupAt(10, 100), null);
        assertEquals(10, dropped.pickupDelay(100));
        assertEquals(4, dropped.pickupDelay(106));
        assertEquals(0, dropped.pickupDelay(200));
        assertEquals(32767, new DroppedStack(stack, DroppedStack.pickupAt(32767, 100), null).pickupDelay(200));
    }
}
