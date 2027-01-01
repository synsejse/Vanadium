package com.synsenetwork.vanadium.mob;

import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a hand is only looked up again for another stack, and never answers for what it no longer holds. */
final class HeldFoodTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.WHEAT);
        bind(Items.CARROT);
        bind(Items.STICK);
    }

    private final HeldFood hand = new HeldFood(this::lookUp);
    private int lookups;

    @SuppressWarnings("deprecation")
    private static void bind(Item item) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
    }

    /** In place of the tags, which only a server has. */
    private int lookUp(ItemStack held) {
        this.lookups++;
        if (held.is(Items.WHEAT)) {
            return HeldFood.COW | HeldFood.SHEEP;
        }
        return held.is(Items.CARROT) ? HeldFood.PIG : 0;
    }

    @Test
    void allSpeciesShareOneLookup() {
        ItemStack wheat = new ItemStack(Items.WHEAT, 2);
        for (int i = 0; i < 10; i++) {
            assertTrue(this.hand.attracts(HeldFood.COW, wheat));
            assertTrue(this.hand.attracts(HeldFood.SHEEP, wheat));
            assertFalse(this.hand.attracts(HeldFood.PIG, wheat));
            assertFalse(this.hand.attracts(HeldFood.CHICKEN, wheat));
        }
        assertEquals(1, this.lookups);
    }

    @Test
    void anEmptyHandIsNeverLookedUp() {
        assertFalse(this.hand.attracts(HeldFood.COW, ItemStack.EMPTY));
        assertFalse(this.hand.attracts(HeldFood.COW, new ItemStack(Items.WHEAT, 0)));
        assertEquals(0, this.lookups);
    }

    @Test
    void anotherStackCountsAtOnce() {
        assertFalse(this.hand.attracts(HeldFood.PIG, new ItemStack(Items.STICK, 1)));
        assertTrue(this.hand.attracts(HeldFood.PIG, new ItemStack(Items.CARROT, 1)));
        assertFalse(this.hand.attracts(HeldFood.PIG, new ItemStack(Items.WHEAT, 1)));
        assertFalse(this.hand.attracts(HeldFood.PIG, ItemStack.EMPTY));
    }

    /** Feeding takes one from the same stack, and whoever asks next must not see the last of it. */
    @Test
    void aStackThatIsUsedUpAttractsNobodyUntilItIsFilledAgain() {
        ItemStack wheat = new ItemStack(Items.WHEAT, 1);
        assertTrue(this.hand.attracts(HeldFood.COW, wheat));
        wheat.shrink(1);
        assertFalse(this.hand.attracts(HeldFood.COW, wheat));
        wheat.setCount(1);
        assertTrue(this.hand.attracts(HeldFood.COW, wheat));
        assertEquals(1, this.lookups);
    }
}
