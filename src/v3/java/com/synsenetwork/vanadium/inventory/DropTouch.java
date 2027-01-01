package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import net.minecraft.world.phys.AABB;

/**
 * Where a drop is, and where somebody reaches.
 *
 * @param dropBody the image that {@code dropBox} is from
 * @param reach    from an image that the plan requires, too: the player's or the hopper's
 */
public record DropTouch(Image<?> dropBody, AABB dropBox, AABB reach) {
    /** Where a player on foot picks items up. */
    public static AABB reachOf(AABB player) {
        return player.inflate(1.0, 0.5, 1.0);
    }

    /** Where a player in a vehicle does. */
    public static AABB reachOf(AABB player, AABB vehicle) {
        return player.minmax(vehicle).inflate(1.0, 0.0, 1.0);
    }

    /** The plan depends on the drop's body from then on. */
    boolean touches(Plan plan) {
        plan.require(this.dropBody);
        return this.dropBody.isPresent() && this.reach.intersects(this.dropBox);
    }
}
