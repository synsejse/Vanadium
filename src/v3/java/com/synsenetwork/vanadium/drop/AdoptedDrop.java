package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * A vanilla item that has turns of its own, and what the server thread has made of them: the vanilla item follows the
 * published one, and whatever differs from what it was given comes from somebody else. All of it is the server
 * thread's, except {@link #state}.
 */
final class AdoptedDrop {
    final ItemEntity item;
    final DropTurn turn;
    final TurnHandle handle;

    /** The latest that is published. */
    DropRange range;

    /** The {@link DropState#ticks} and {@link DropState#landings} of what the vanilla item was given last. */
    int installedTicks;
    int landings;

    /** The game time of the vanilla item's last tick. */
    long lastTick;

    /** What the vanilla item was given last. */
    private Vec3 position;
    private Vec3 velocity;
    private int age;
    private int pickupDelay;

    AdoptedDrop(ItemEntity item, DropTurn turn, TurnHandle handle, DropRange range, int installedTicks,
                long lastTick) {
        this.item = item;
        this.turn = turn;
        this.handle = handle;
        this.range = range;
        this.installedTicks = installedTicks;
        this.lastTick = lastTick;
        this.noteGiven();
    }

    /** The published state, or null if the item has gone back to vanilla. Any thread. */
    @Nullable DropState state() {
        return this.turn.state();
    }

    /** After the vanilla item was given another state. */
    void noteGiven() {
        this.position = this.item.position();
        this.velocity = this.item.getDeltaMovement();
        this.age = this.item.getAge();
        this.pickupDelay = ((ItemEntityAccess) this.item).vanadium$pickupDelay();
    }

    /** Whether somebody has moved or pushed the vanilla item or set its timers, such as an explosion or a merge. */
    boolean wasChanged() {
        return !this.item.position().equals(this.position) || !this.item.getDeltaMovement().equals(this.velocity)
                || this.item.getAge() != this.age
                || ((ItemEntityAccess) this.item).vanadium$pickupDelay() != this.pickupDelay;
    }
}
