package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import org.jspecify.annotations.Nullable;

/** What is in a furnace's three slots, each null if it is empty. Any thread, except for {@link #of}. */
record FurnaceContents(@Nullable HeldStack input, @Nullable HeldStack fuel, @Nullable HeldStack output) {
    /** Vanilla's numbers of the slots. */
    static final int INPUT = 0;
    static final int FUEL = 1;
    static final int OUTPUT = 2;

    /** Server thread. */
    static FurnaceContents of(FurnaceAccess live, ItemIdentities identities) {
        return new FurnaceContents(identities.hold(live.vanadium$stack(INPUT)),
                identities.hold(live.vanadium$stack(FUEL)), identities.hold(live.vanadium$stack(OUTPUT)));
    }

    /** Whether one more result fits, as vanilla's {@code canBurn} decides. */
    boolean hasRoomFor(FurnaceRecipe recipe) {
        return this.output == null || this.output.item() == recipe.result().item()
                && this.output.count() + recipe.result().count() <= recipe.maxOutput();
    }

    /**
     * These contents after the furnace did to them what led from one state of its slots to a later one. Somebody may
     * have added or taken items since the first. Null if what the furnace used is no longer here, or if its results
     * don't fit.
     *
     * @param recipe what it cooked; null only if it cooked nothing
     */
    @Nullable FurnaceContents afterWork(FurnaceContents from, FurnaceContents to, @Nullable FurnaceRecipe recipe) {
        int cooked = count(from.input) - count(to.input);
        if (cooked > 0 && !has(this.input, itemOf(from.input), cooked)) {
            return null;
        }

        HeldStack fuel = this.fuel;
        if (to.fuel == null || itemOf(from.fuel) == to.fuel.item()) {
            int burnt = count(from.fuel) - count(to.fuel);
            if (burnt > 0 && !has(fuel, itemOf(from.fuel), burnt)) {
                return null;
            }
            fuel = withFewer(fuel, burnt);
        } else {
            // The last one left something else in the slot, which has to have been that one's alone.
            if (fuel == null || !fuel.equals(from.fuel)) {
                return null;
            }
            fuel = to.fuel;
        }

        HeldStack output = this.output;
        int produced = count(to.output) - count(from.output);
        if (produced > 0) {
            if (output == null) {
                output = to.output.withCount(produced);
            } else if (recipe == null || output.item() != to.output.item()
                    || output.count() + produced > recipe.maxOutput()) {
                return null;
            } else {
                output = output.withCount(output.count() + produced);
            }
        }
        return new FurnaceContents(withFewer(this.input, cooked), fuel, output);
    }

    private static int count(@Nullable HeldStack stack) {
        return stack == null ? 0 : stack.count();
    }

    private static @Nullable ItemIdentity itemOf(@Nullable HeldStack stack) {
        return stack == null ? null : stack.item();
    }

    private static boolean has(@Nullable HeldStack stack, @Nullable ItemIdentity item, int count) {
        return stack != null && stack.item() == item && stack.count() >= count;
    }

    /** @param fewer no more than there are */
    static @Nullable HeldStack withFewer(@Nullable HeldStack stack, int fewer) {
        if (stack == null || fewer == 0) {
            return stack;
        }
        return stack.count() == fewer ? null : stack.withCount(stack.count() - fewer);
    }
}
