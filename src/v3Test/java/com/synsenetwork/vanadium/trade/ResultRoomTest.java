package com.synsenetwork.vanadium.trade;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static com.synsenetwork.vanadium.trade.TradeFixture.STACK;
import static com.synsenetwork.vanadium.trade.TradeFixture.bread;
import static com.synsenetwork.vanadium.trade.TradeFixture.dirt;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class ResultRoomTest {
    private static final int SLOTS = 4;

    /** Has vanilla's own way to put a result away. */
    private static final class Inventory extends AbstractContainerMenu {
        private Inventory() {
            super(null, 0);
            SimpleContainer items = new SimpleContainer(SLOTS);
            for (int slot = 0; slot < SLOTS; slot++) {
                this.addSlot(new Slot(items, slot, 0, 0));
            }
        }

        private Inventory with(ItemStack... stacks) {
            for (int slot = 0; slot < stacks.length; slot++) {
                this.getSlot(slot).set(stacks[slot]);
            }
            return this;
        }

        private int room(ItemStack result) {
            return ResultRoom.of(result, this.slots);
        }

        /** How many of them have no room. */
        private int store(ItemStack result) {
            this.moveItemStackTo(result, 0, SLOTS, true);
            return result.getCount();
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slot) {
            throw new UnsupportedOperationException("nobody clicks here");
        }

        @Override
        public boolean stillValid(Player player) {
            return true;
        }
    }

    private static ItemStack loaves(int count) {
        return bread(count).toItemStack();
    }

    private static ItemStack dirtStack() {
        return dirt(STACK).toItemStack();
    }

    private static ItemStack unstackable(ItemStack stack) {
        stack.set(DataComponents.MAX_STACK_SIZE, 1);
        return stack;
    }

    @Test
    void stacksOfTheSameItemAndOneEmptySlotCount() {
        assertEquals(0, new Inventory().with(dirtStack(), dirtStack(), loaves(STACK), dirtStack()).room(loaves(2)));
        assertEquals(3, new Inventory().with(dirtStack(), loaves(STACK - 1), loaves(STACK - 2), dirtStack())
                .room(loaves(4)));
        assertEquals(STACK + 1, new Inventory().with(dirtStack(), loaves(STACK - 1)).room(loaves(2)));
    }

    @Test
    void otherComponentsNeedASlotOfTheirOwn() {
        ItemStack marked = loaves(1);
        marked.set(DataComponents.REPAIR_COST, 1);
        assertEquals(0, new Inventory().with(marked, dirtStack(), dirtStack(), dirtStack()).room(loaves(1)));
        assertEquals(1, new Inventory().with(unstackable(loaves(1)), dirtStack(), dirtStack())
                .room(unstackable(loaves(1))));
    }

    @Test
    void vanillaPutsAwayJustAsMany() {
        for (int seed = 0; seed < 2000; seed++) {
            Random random = new Random(seed);
            Inventory inventory = new Inventory();
            for (int slot = 0; slot < SLOTS; slot++) {
                inventory.getSlot(slot).set(switch (random.nextInt(5)) {
                    case 0 -> ItemStack.EMPTY;
                    case 1 -> loaves(STACK - random.nextInt(20));
                    case 2 -> unstackable(loaves(1));
                    default -> dirtStack();
                });
            }
            ItemStack result = random.nextInt(4) == 0 ? unstackable(loaves(1)) : loaves(1 + random.nextInt(STACK));
            int count = result.getCount();
            int room = inventory.room(result);
            assertEquals(Math.max(0, count - room), inventory.store(result), "with seed " + seed);
        }
    }
}
