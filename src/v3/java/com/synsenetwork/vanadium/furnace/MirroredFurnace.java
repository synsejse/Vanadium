package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/** A live furnace that has turns, and how much of what they did is in it. Server thread. */
final class MirroredFurnace {
    final FurnaceAccess live;
    final TurnHandle handle;

    /** Where its turns publish what they have done. */
    final Slot<FurnaceState> slot;

    /** The state whose contents the live furnace has, unless somebody has touched it since. */
    FurnaceState installed;

    /** What the recipe and the fuel of {@link #installed} are from. */
    FurnaceSupplies supplies;

    /** The clock's slot whose timers of {@link #installed} the live furnace has. */
    long shownAt;

    /** The game time at which the level ticked it last. */
    long tickedAt;

    /** Its turns have ended, and vanilla ticks it. What they published may still have to go. */
    boolean releasing;

    MirroredFurnace(FurnaceAccess live, TurnHandle handle, Slot<FurnaceState> slot, FurnaceState installed,
                    FurnaceSupplies supplies) {
        this.live = live;
        this.handle = handle;
        this.slot = slot;
        this.installed = installed;
        this.supplies = supplies;
        this.shownAt = installed.slot();
    }

    /** Packed block position. */
    long position() {
        return this.slot.key().low();
    }

    /** Lets the live furnace have the timers of a slot, or those before the next event if that isn't installed yet. */
    void show(long now) {
        this.shownAt = now;
        this.live.vanadium$count(this.installed.litAt(now), this.installed.cookedAt(now));
    }

    boolean hasShownTimers() {
        return this.live.vanadium$timers().equals(this.installed.timersAt(this.shownAt));
    }

    boolean hasInstalledContents() {
        FurnaceContents contents = this.installed.contents();
        return isSame(contents.input(), this.live.vanadium$stack(FurnaceContents.INPUT))
                && isSame(contents.fuel(), this.live.vanadium$stack(FurnaceContents.FUEL))
                && isSame(contents.output(), this.live.vanadium$stack(FurnaceContents.OUTPUT));
    }

    private static boolean isSame(@Nullable HeldStack held, ItemStack stack) {
        if (held == null || stack.isEmpty()) {
            return held == null && stack.isEmpty();
        }
        return held.count() == stack.getCount() && held.item().item() == stack.getItem()
                && held.item().components().equals(stack.getComponentsPatch());
    }

    /** Puts contents into the live furnace, which has those in {@code before}. */
    void write(FurnaceContents before, FurnaceContents after) {
        this.write(FurnaceContents.INPUT, before.input(), after.input());
        this.write(FurnaceContents.FUEL, before.fuel(), after.fuel());
        this.write(FurnaceContents.OUTPUT, before.output(), after.output());
    }

    /** Keeps the stack that is there if only its count changes, as vanilla does. */
    private void write(int slot, @Nullable HeldStack before, @Nullable HeldStack after) {
        if (before != null && after != null && before.item() == after.item()) {
            if (before.count() != after.count()) {
                this.live.vanadium$stack(slot).setCount(after.count());
            }
        } else if (before != after) {
            this.live.vanadium$setStack(slot, after == null ? ItemStack.EMPTY : after.toItemStack());
        }
    }
}
