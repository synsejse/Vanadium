package com.synsenetwork.vanadium.projectile;

import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** One tick of an arrow's flight: the host says where it begins, and the arrow's turn how far the blocks let it get. */
public final class FlightStep {
    private final Vec3 from;
    private final Vec3 movement;
    private final Vec3 to;

    /** The turn's until {@link #traced}, then the host's. Null if only vanilla can say. */
    private @Nullable BlockHitResult hit;

    /** Written after the answer. */
    private volatile boolean traced;

    /** Host. Whether the actual clip used this result after the border check. */
    private boolean used;

    /** @param movement the arrow's velocity, in blocks per tick */
    FlightStep(Vec3 from, Vec3 movement) {
        this.from = from;
        this.movement = movement;
        this.to = from.add(movement);
    }

    Vec3 from() {
        return this.from;
    }

    /** Where the arrow is after the step if nothing is in its way. */
    Vec3 to() {
        return this.to;
    }

    /** The turn's, once. */
    void answer(@Nullable BlockHitResult hit) {
        this.hit = hit;
        this.traced = true;
    }

    /** Any thread. */
    boolean isTraced() {
        return this.traced;
    }

    /** Whether an arrow with this position and velocity still takes this step. */
    boolean beginsWith(Vec3 position, Vec3 velocity) {
        return this.from.equals(position) && this.movement.equals(velocity);
    }

    /** Host, once traced. Null if only vanilla can say. */
    @Nullable BlockHitResult hit() {
        return this.hit;
    }

    /**
     * Host, once traced: the answer to vanilla's search for the first block. Null if vanilla has to search, because it
     * asks for another path or the step meets the world border, which the turn doesn't know.
     */
    public @Nullable BlockHitResult hitFor(ClipContext context, WorldBorder border) {
        BlockHitResult hit = this.hit;
        if (hit == null || !this.from.equals(context.getFrom()) || !this.to.equals(context.getTo())) {
            return null;
        }
        if (border.isWithinBounds(this.from) && !border.isWithinBounds(hit.getLocation())) {
            return null;
        }
        this.used = true;
        return hit;
    }

    boolean used() {
        return this.used;
    }
}
