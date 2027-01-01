package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static com.synsenetwork.vanadium.menu.PlainMenu.dirt;
import static com.synsenetwork.vanadium.menu.PlainMenu.pearls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which changes of the live slots a result of {@link ClickRules} bears. In a single chest's menu. */
final class ClickResultTest {
    /** The menu's numbers of the player's first slot and of the hotbar's last. */
    private static final int MAIN = 27;
    private static final int LAST_HOTBAR = 62;

    private static final int RANDOM_CLICKS = 5_000;

    /** So that a click with shift passes many slots before it finds room, if it finds any. */
    private static final int FILLED_OF_HUNDRED = 95;

    private final HeldStack[] chest = PlainMenu.emptyContainer();
    private final HeldStack[] player = PlainMenu.emptyPlayer();
    private final PlainMenu menu = new PlainMenu(this.chest, this.player);

    /** Only looks at the slots. */
    private record Looking(PlainMenu menu) implements MenuHost {
        @Override
        public boolean isExactly(int slot, @Nullable HeldStack stack) {
            return this.menu.isExactly(slot, stack);
        }

        @Override
        public boolean hasRoomFor(int slot, ItemIdentity item) {
            return this.menu.hasRoomFor(slot, item);
        }

        @Override
        public @Nullable HeldStack hold(int slot) {
            throw new UnsupportedOperationException("a check copies nothing");
        }

        @Override
        public boolean land(@Nullable ClickResult result) {
            throw new UnsupportedOperationException("a check lands nothing");
        }
    }

    private ClickResult quickMove(int slot) {
        return this.menu.decide(new MenuClick(slot, MenuClick.Kind.QUICK_MOVE));
    }

    /** Whether the result still holds with this stack in the slot, which then gets back what it had. */
    private boolean holdsWith(ClickResult result, int slot, @Nullable HeldStack stack) {
        HeldStack before = this.menu.get(slot);
        this.menu.set(slot, stack);
        boolean current = result.isCurrent(new Looking(this.menu));
        this.menu.set(slot, before);
        return current;
    }

    @Test
    void passedSlotsMayChangeAsLongAsTheyHaveNoRoom() {
        this.chest[0] = pearls(3);
        this.chest[1] = dirt(64);
        this.player[0] = dirt(9);
        ClickResult result = this.quickMove(MAIN);

        assertTrue(this.holdsWith(result, 0, pearls(1)));
        assertTrue(this.holdsWith(result, 0, dirt(64)));
        assertTrue(this.holdsWith(result, 1, pearls(16)));
        assertFalse(this.holdsWith(result, 0, null));
        assertFalse(this.holdsWith(result, 0, dirt(63)));
        assertFalse(this.holdsWith(result, 1, dirt(63)));
        assertFalse(this.holdsWith(result, 1, null));
    }

    /** The whole container is searched for a stack to fill up, but not for an empty slot. */
    @Test
    void behindTheChosenSlotOnlyAStackWithRoomMatters() {
        this.chest[10] = pearls(3);
        this.player[0] = dirt(9);
        ClickResult result = this.quickMove(MAIN);

        assertTrue(this.holdsWith(result, 10, null));
        assertTrue(this.holdsWith(result, 20, pearls(3)));
        assertFalse(this.holdsWith(result, 26, dirt(1)));
    }

    @Test
    void afterTheLastItemNoSlotMatters() {
        this.chest[3] = dirt(60);
        this.player[0] = dirt(4);
        ClickResult result = this.quickMove(MAIN);

        // An empty slot before the stack was there all along.
        assertTrue(this.holdsWith(result, 0, pearls(1)));
        assertTrue(this.holdsWith(result, 4, dirt(1)));
        assertFalse(this.holdsWith(result, 2, dirt(1)));
        assertFalse(this.holdsWith(result, 3, dirt(61)));
    }

    /** It fills two stacks with other slots before, between and behind them, and takes an empty one before both. */
    @Test
    void aSplitStackDependsOnAllThatItPassed() {
        Arrays.fill(this.player, 0, MenuPart.INVENTORY_SLOTS, pearls(16));
        this.menu.set(LAST_HOTBAR - 1, null);
        this.menu.set(LAST_HOTBAR - 3, dirt(60));
        this.menu.set(LAST_HOTBAR - 5, dirt(60));
        this.chest[0] = dirt(20);
        ClickResult result = this.quickMove(0);
        assertEquals(4, result.changes().size());

        assertTrue(result.isCurrent(new Looking(this.menu)));
        assertTrue(this.holdsWith(result, MAIN, null));
        assertTrue(this.holdsWith(result, LAST_HOTBAR, pearls(1)));
        assertFalse(this.holdsWith(result, LAST_HOTBAR, null));
        assertFalse(this.holdsWith(result, LAST_HOTBAR - 4, dirt(1)));
        assertFalse(this.holdsWith(result, MAIN, dirt(1)));
    }

    @Test
    void withoutRoomEverySlotMatters() {
        Arrays.fill(this.chest, pearls(16));
        Arrays.fill(this.player, pearls(16));
        this.chest[0] = dirt(20);
        ClickResult result = this.quickMove(0);
        for (int slot = MAIN; slot <= LAST_HOTBAR; slot++) {
            assertTrue(this.holdsWith(result, slot, pearls(1)));
            assertFalse(this.holdsWith(result, slot, null));
            assertFalse(this.holdsWith(result, slot, dirt(1)));
        }
        assertTrue(this.holdsWith(result, this.menu.cursor(), null));
        assertTrue(this.holdsWith(result, 1, null));
    }

    /** A result holds exactly when the click would come to the same changes again. */
    @Test
    void aResultHoldsIfAndOnlyIfItWouldBeTheSame() {
        Random random = new Random(0);
        int held = 0;
        for (int i = 0; i < RANDOM_CLICKS; i++) {
            for (int slot = 0; slot <= this.menu.cursor(); slot++) {
                this.menu.set(slot, randomStack(random));
            }
            MenuClick.Kind kind = MenuClick.Kind.values()[random.nextInt(MenuClick.Kind.values().length)];
            MenuClick click = new MenuClick(random.nextInt(this.menu.cursor()), kind);
            ClickResult result = this.menu.decide(click);
            for (int changes = random.nextInt(4); changes > 0; changes--) {
                this.menu.set(random.nextInt(this.menu.cursor() + 1), randomStack(random));
            }

            boolean current = result.isCurrent(new Looking(this.menu));
            assertEquals(result.changes().equals(this.menu.decide(click).changes()), current,
                    "click " + i + ", " + click);
            held += current ? 1 : 0;
        }
        assertTrue(held > 0 && held < RANDOM_CLICKS, held + " results held");
    }

    private static @Nullable HeldStack randomStack(Random random) {
        if (random.nextInt(100) >= FILLED_OF_HUNDRED) {
            return null;
        }
        // Many are full.
        return random.nextBoolean() ? dirt(Math.min(64, 1 + random.nextInt(128)))
                : pearls(Math.min(16, 1 + random.nextInt(32)));
    }
}
