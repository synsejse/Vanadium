package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Slot;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A live container and what turns have been told of it. The live one is what counts: vanilla's code and players change
 * it at any time between two hopper ticks, and it is what gets saved. Server thread.
 */
final class MirroredContainer {
    /** Not {@link ContainerInventory#KIND}: vanilla saves the live container, so no save cut may have its copy. */
    static final Kind<ContainerInventory> KIND = Kind.inMemory(300, "hopper container");

    /** The same one for as long as it has users: their turns keep it, too. */
    final Slot<ContainerInventory> slot;

    /** The hoppers that move items in or out of it, or are it. */
    final List<MirroredHopper> users = new ArrayList<>();

    private Container live;

    /** The life of the image that was made of {@link #contents}, or {@link CompletedTransfer#UNTOUCHED} for none. */
    private long life = CompletedTransfer.UNTOUCHED;

    /** What the live container had when its image was made. Null before the first. */
    private @Nullable ContainerInventory contents;

    /** What a hopper's cooldown was set to last. Another one means that vanilla's code has moved items. */
    private int knownCooldown;

    MirroredContainer(Slot<ContainerInventory> slot, Container live) {
        this.slot = slot;
        this.live = live;
        this.knownCooldown = cooldownOf(live);
    }

    /** Packed block position. */
    long position() {
        return this.slot.key().low();
    }

    private static int cooldownOf(Container container) {
        return container instanceof HopperAccess hopper ? hopper.vanadium$cooldown() : 0;
    }

    Container live() {
        return this.live;
    }

    long life() {
        return this.life;
    }

    /** What was captured or installed last. */
    ContainerInventory contents() {
        return Objects.requireNonNull(this.contents, "never captured");
    }

    /** Goes on with the container that is at the place, which another may have been before. */
    void follow(Container live) {
        if (this.live != live) {
            this.live = live;
            this.knownCooldown = cooldownOf(live);
            this.invalidate();
        }
    }

    /** Has the container captured again, and refuses every transfer that started from its image. */
    void invalidate() {
        this.life = CompletedTransfer.UNTOUCHED;
    }

    boolean isCaptured() {
        return this.life != CompletedTransfer.UNTOUCHED;
    }

    void captured(ContainerInventory contents, long life) {
        this.contents = contents;
        this.life = life;
    }

    /** Whether the live container still has exactly the items that it was captured with, each in its slot. */
    boolean isUnchanged() {
        HeldSlots slots = this.contents().slots();
        if (this.live.getContainerSize() != slots.size()) {
            return false;
        }

        for (int i = 0; i < slots.size(); i++) {
            if (!isSame(slots.get(i), this.live.getItem(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSame(@Nullable HeldStack held, ItemStack stack) {
        if (held == null || stack.isEmpty()) {
            return held == null && stack.isEmpty();
        }
        return held.count() == stack.getCount() && held.item().item() == stack.getItem()
                && held.item().components().equals(stack.getComponentsPatch());
    }

    /** Puts what a transfer has changed into the live container, which {@linkplain #isUnchanged is unchanged}. */
    void install(ContainerInventory after, long life) {
        HeldSlots before = this.contents().slots();
        this.captured(after, life);
        for (int i = 0; i < before.size(); i++) {
            HeldStack stack = after.slots().get(i);
            if (stack != before.get(i)) {
                this.live.setItem(i, stack == null ? ItemStack.EMPTY : stack.toItemStack());
            }
        }
    }

    boolean hasKnownCooldown() {
        return cooldownOf(this.live) == this.knownCooldown;
    }

    void setCooldown(int ticks) {
        ((HopperAccess) this.live).vanadium$setCooldown(ticks);
        this.knownCooldown = ticks;
    }
}
