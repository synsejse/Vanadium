package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.publication.Kind;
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

    /** {@link #life} while there is no image to start from. No image that holds something has this life. */
    private static final long NOT_CAPTURED = 0;

    final SharedContainer shared;

    /** The hoppers that move items in or out of it, or are it. */
    private final List<MirroredHopper> users = new ArrayList<>();

    private Container live;

    /** The life of the images that began with what the live container had, or {@link #NOT_CAPTURED}. */
    private long life = NOT_CAPTURED;

    /** Of the image that has {@link #contents}. Turns can have published later ones, which aren't installed yet. */
    private long revision;

    /** What the live container had when it was captured or last installed. Null before the first capture. */
    private @Nullable ContainerInventory contents;

    /** What a hopper's cooldown was set to last. Another one means that vanilla's code has moved items. */
    private int knownCooldown;

    MirroredContainer(SharedContainer shared, Container live) {
        this.shared = shared;
        this.live = live;
        this.knownCooldown = cooldownOf(live);
    }

    /** Packed block position. */
    long position() {
        return this.shared.slot.key().low();
    }

    List<MirroredHopper> users() {
        return this.users;
    }

    void addUser(MirroredHopper hopper) {
        this.users.add(hopper);
        this.shared.add(hopper.handle);
    }

    void removeUser(MirroredHopper hopper) {
        this.users.remove(hopper);
        this.shared.remove(hopper.handle);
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

    long revision() {
        return this.revision;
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
        this.life = NOT_CAPTURED;
    }

    boolean isCaptured() {
        return this.life != NOT_CAPTURED;
    }

    /** After a new life has begun with what the live container has. */
    void captured(ContainerInventory contents, long life) {
        this.contents = contents;
        this.life = life;
        this.revision = 0;
    }

    /** Whether the live container still has exactly the {@link #contents}, each item in its slot. */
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

    /**
     * Puts what the next revision has changed into the live container, which {@linkplain #isUnchanged is unchanged}.
     */
    void install(ContainerInventory after) {
        HeldSlots before = this.contents().slots();
        this.contents = after;
        this.revision++;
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
