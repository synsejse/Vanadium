package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import org.jspecify.annotations.Nullable;

/**
 * What {@code AbstractContainerMenu.doClick} and {@code ChestMenu.quickMoveStack} do in a chest's menu, where every
 * slot takes and gives everything. Any worker. Items only change places here: none comes or goes.
 */
final class ClickRules {
    private ClickRules() {
    }

    static void apply(MenuClick click, MenuDraft draft) {
        if (click.kind() == MenuClick.Kind.QUICK_MOVE) {
            quickMove(click.slot(), draft);
        } else {
            pickUp(click, draft);
        }
    }

    private static void pickUp(MenuClick click, MenuDraft draft) {
        boolean all = click.kind() == MenuClick.Kind.PRIMARY;
        HeldStack there = draft.get(click.slot());
        HeldStack carried = draft.get(draft.cursor());
        HeldStack thereAfter = there;
        HeldStack carriedAfter = carried;

        if (there == null && carried != null) {
            int placed = all ? Math.min(carried.count(), carried.item().maxCount()) : 1;
            thereAfter = carried.withCount(placed);
            carriedAfter = without(carried, placed);
        } else if (there != null && carried == null) {
            int taken = all ? there.count() : (there.count() + 1) / 2;
            thereAfter = without(there, taken);
            carriedAfter = there.withCount(taken);
        } else if (there != null && there.item() == carried.item()) {
            int room = there.item().maxCount() - there.count();
            int placed = Math.min(all ? carried.count() : 1, room);
            if (placed > 0) {
                thereAfter = there.withCount(there.count() + placed);
                carriedAfter = without(carried, placed);
            }
        } else if (there != null) {
            thereAfter = carried;
            carriedAfter = there;
        }

        draft.set(click.slot(), thereAfter);
        draft.set(draft.cursor(), carriedAfter);
    }

    /** To the player from the last slot of the hotbar on backwards, and to the container from its first on. */
    private static void quickMove(int slot, MenuDraft draft) {
        HeldStack stack = draft.get(slot);
        if (stack == null) {
            draft.set(slot, null);
            return;
        }

        boolean fromContainer = slot < draft.containerSlots();
        int first = fromContainer ? draft.cursor() - 1 : 0;
        int end = fromContainer ? draft.containerSlots() - 1 : draft.containerSlots();
        int step = fromContainer ? -1 : 1;
        int maxCount = stack.item().maxCount();
        int left = stack.count();
        int mergeEnd = first;
        for (; mergeEnd != end && left > 0; mergeEnd += step) {
            HeldStack there = draft.get(mergeEnd);
            if (there != null && there.item() == stack.item() && there.count() < maxCount) {
                int added = Math.min(left, maxCount - there.count());
                draft.set(mergeEnd, there.withCount(there.count() + added));
                left -= added;
            }
        }

        // What is left is no more than a stack, so one empty slot is enough.
        int spaceEnd = first;
        if (left > 0) {
            while (spaceEnd != end && draft.get(spaceEnd) != null) {
                spaceEnd += step;
            }
            if (spaceEnd != end) {
                draft.set(spaceEnd, stack.withCount(left));
                left = 0;
            }
        }
        draft.noteSearch(new SlotSearch(stack.item(), first, step, mergeEnd, spaceEnd));
        draft.set(slot, left == stack.count() ? stack : without(stack, stack.count() - left));
    }

    private static @Nullable HeldStack without(HeldStack stack, int count) {
        return stack.count() == count ? null : stack.withCount(stack.count() - count);
    }
}
