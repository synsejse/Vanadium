package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * A place for a new portal.
 *
 * @param corner the lowest corner of its opening
 * @param axis   the one that its opening stretches along
 * @param room   what was there when it was found
 */
record PortalSite(BlockPos corner, Direction.Axis axis, Room room) {
    /** The opening of a portal that vanilla builds, in blocks. Its frame is one block wide. */
    static final int WIDTH = 2;
    static final int HEIGHT = 3;

    enum Room {
        /** Ground to stand on, and air above it, for the frame and on both of its sides. */
        WIDE,
        /** The same, but only for the frame itself. */
        NARROW,
        /** Nothing suitable was near, so a place is cleared and gets a floor. */
        NONE
    }

    /** From one side of the opening to the other. */
    Direction across() {
        return Direction.get(Direction.AxisDirection.POSITIVE, this.axis);
    }

    /**
     * Whether a border lets a portal stand here, by vanilla's rule for this kind of place. Another border may have led
     * to a better one, but then each step of one that moves would begin the search again.
     */
    boolean isAllowed(SiteBounds bounds) {
        int x = this.corner.getX();
        int z = this.corner.getZ();
        if (this.room == Room.NONE) {
            return bounds.clamp(x, this.corner.getY(), z).equals(this.corner);
        }
        Direction across = this.across();
        return bounds.contains(x, z) && bounds.contains(x + across.getStepX(), z + across.getStepZ());
    }
}
