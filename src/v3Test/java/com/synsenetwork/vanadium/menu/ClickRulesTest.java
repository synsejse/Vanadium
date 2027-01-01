package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static com.synsenetwork.vanadium.menu.PlainMenu.dirt;
import static com.synsenetwork.vanadium.menu.PlainMenu.pearls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** In a single chest's menu. {@link MenuParity} compares the rules with vanilla's on a server. */
final class ClickRulesTest {
    /** The menu's numbers of the player's first slot and of the hotbar's last. */
    private static final int MAIN = 27;
    private static final int LAST_HOTBAR = 62;

    private final HeldStack[] chest = PlainMenu.emptyContainer();
    private final HeldStack[] player = PlainMenu.emptyPlayer();
    private final PlainMenu menu = new PlainMenu(this.chest, this.player);

    /** Clicks slot 0 with these stacks there and on the cursor, and checks both. */
    private void assertClick(MenuClick.Kind kind, @Nullable HeldStack there, @Nullable HeldStack carried,
            @Nullable HeldStack thereAfter, @Nullable HeldStack carriedAfter) {
        this.menu.set(0, there);
        this.menu.set(this.menu.cursor(), carried);
        this.menu.click(new MenuClick(0, kind));
        assertEquals(thereAfter, this.menu.get(0), "in the slot");
        assertEquals(carriedAfter, this.menu.get(this.menu.cursor()), "on the cursor");
    }

    private void quickMove(int slot) {
        this.menu.click(new MenuClick(slot, MenuClick.Kind.QUICK_MOVE));
    }

    @Test
    void aLeftClickMovesAllThatFits() {
        MenuClick.Kind left = MenuClick.Kind.PRIMARY;
        this.assertClick(left, null, null, null, null);
        this.assertClick(left, dirt(9), null, null, dirt(9));
        this.assertClick(left, null, dirt(9), dirt(9), null);
        this.assertClick(left, dirt(60), dirt(9), dirt(64), dirt(5));
        this.assertClick(left, dirt(64), dirt(9), dirt(64), dirt(9));
        this.assertClick(left, pearls(15), pearls(3), pearls(16), pearls(2));
        this.assertClick(left, dirt(9), pearls(3), pearls(3), dirt(9));
    }

    @Test
    void aRightClickTakesHalfOrPlacesOne() {
        MenuClick.Kind right = MenuClick.Kind.SECONDARY;
        this.assertClick(right, null, null, null, null);
        this.assertClick(right, dirt(9), null, dirt(4), dirt(5));
        this.assertClick(right, dirt(1), null, null, dirt(1));
        this.assertClick(right, null, dirt(9), dirt(1), dirt(8));
        this.assertClick(right, null, dirt(1), dirt(1), null);
        this.assertClick(right, dirt(63), dirt(2), dirt(64), dirt(1));
        this.assertClick(right, dirt(64), dirt(2), dirt(64), dirt(2));
        this.assertClick(right, dirt(9), pearls(3), pearls(3), dirt(9));
    }

    @Test
    void aShiftClickFillsTheHotbarFromItsEnd() {
        this.menu.set(0, dirt(9));
        this.quickMove(0);
        assertNull(this.menu.get(0));
        assertEquals(dirt(9), this.menu.get(LAST_HOTBAR));
    }

    /** Although empty slots come before them. */
    @Test
    void aShiftClickMergesBeforeItTakesAnEmptySlot() {
        this.menu.set(0, dirt(20));
        this.menu.set(MAIN, dirt(60));
        this.menu.set(MAIN + 1, dirt(54));
        this.quickMove(0);
        assertNull(this.menu.get(0));
        assertEquals(dirt(64), this.menu.get(MAIN + 1));
        assertEquals(dirt(64), this.menu.get(MAIN));
        assertEquals(dirt(6), this.menu.get(LAST_HOTBAR));
    }

    @Test
    void aShiftClickFillsTheContainerFromItsStart() {
        this.menu.set(1, pearls(10));
        this.menu.set(LAST_HOTBAR, pearls(16));
        this.quickMove(LAST_HOTBAR);
        assertNull(this.menu.get(LAST_HOTBAR));
        assertEquals(pearls(16), this.menu.get(1));
        assertEquals(pearls(10), this.menu.get(0));
    }

    @Test
    void whatDoesNotFitStays() {
        Arrays.fill(this.player, pearls(16));
        this.menu.set(0, dirt(20));
        this.quickMove(0);
        assertEquals(dirt(20), this.menu.get(0));

        this.menu.set(MAIN, dirt(60));
        this.quickMove(0);
        assertEquals(dirt(16), this.menu.get(0));
        assertEquals(dirt(64), this.menu.get(MAIN));
    }

    /** It has slots in the same part as the inventory, but is none of them. */
    @Test
    void aShiftClickLeavesTheCursorAlone() {
        Arrays.fill(this.player, pearls(16));
        this.menu.set(this.menu.cursor(), dirt(1));
        this.menu.set(0, dirt(20));
        this.quickMove(0);
        assertEquals(dirt(1), this.menu.get(this.menu.cursor()));
        assertEquals(dirt(20), this.menu.get(0));
    }
}
