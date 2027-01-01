package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.SlotKey;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * What an item entity on the ground is worth, and who may take it. Where it is and how it moves belong to its body,
 * which the host creates and retires in the same plan. Once it is taken, its slot is absent with the life that ended.
 *
 * @param pickupAt the game time from which players can take it, or {@link #NEVER}
 * @param owner    the only player who can take it, or null for anyone; vanilla's {@code target}
 */
public record DroppedStack(HeldStack stack, long pickupAt, @Nullable UUID owner) {
    public static final Kind<DroppedStack> KIND = Kind.saved(200, "dropped stack");
    public static final long NEVER = Long.MAX_VALUE;

    /** What vanilla's {@code pickupDelay} has for {@link #NEVER}. */
    private static final int ENDLESS_DELAY = 32767;

    public static SlotKey<DroppedStack> key(int dimension, UUID entity) {
        return new SlotKey<>(dimension, KIND, entity.getMostSignificantBits(), entity.getLeastSignificantBits());
    }

    /** @param pickupDelay vanilla's, in ticks from {@code gameTime} */
    public static long pickupAt(int pickupDelay, long gameTime) {
        return pickupDelay == ENDLESS_DELAY ? NEVER : gameTime + pickupDelay;
    }

    /** What vanilla saves as {@code PickupDelay}. */
    public int pickupDelay(long gameTime) {
        if (this.pickupAt == NEVER) {
            return ENDLESS_DELAY;
        }
        return Math.clamp(this.pickupAt - gameTime, 0, ENDLESS_DELAY - 1);
    }

    DroppedStack withStack(HeldStack stack) {
        return new DroppedStack(stack, this.pickupAt, this.owner);
    }

    boolean isFor(UUID player, long gameTime) {
        return gameTime >= this.pickupAt && (this.owner == null || this.owner.equals(player));
    }
}
